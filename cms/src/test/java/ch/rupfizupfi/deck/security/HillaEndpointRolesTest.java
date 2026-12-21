package ch.rupfizupfi.deck.security;

import com.vaadin.flow.server.Mode;
import com.vaadin.flow.server.startup.ApplicationConfiguration;
import com.vaadin.hilla.EndpointController;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * {@code @RolesAllowed("ADMIN")} on a {@code @BrowserCallable} is enforced on the request path, at
 * Hilla's {@code /connect/<service>/<method>} URL, not only by the view's {@code rolesAllowed}: a
 * USER session is refused, an ADMIN one admitted. Each call carries the masked CSRF token the
 * Hilla client sends, so a refusal is the role check and not the token check. Same context
 * configuration as {@code ApplicationContextTest}, so the cached context is shared.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:cms-context-test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DEFAULT_NULL_ORDERING=HIGH",
        "vaadin.launch-browser=false"
})
@ActiveProfiles("dev")
class HillaEndpointRolesTest {

    /** Refused by {@code SettingService}'s own validation before any file is read or written. */
    private static final String UNKNOWN_SETTING = "{\"value\":{\"key\":\"no.such.setting\",\"value\":1}}";

    @Autowired
    WebApplicationContext context;

    @Autowired
    Filter springSecurityFilterChain;

    private MockMvc mvc;

    /**
     * MockMvc runs no servlet container initializer, so two things Vaadin's start-up does are done
     * here. The route rules ahead of the endpoint matcher ask Hilla's {@code RouteUtil} whether the
     * path is a client view, which reads the {@link ApplicationConfiguration} an initializer would
     * have stored: a production-mode one stands in (no client routes on the test classpath, so no
     * path is a view). And the endpoint registry, which Vaadin's service init fills, is filled from
     * the {@code @BrowserCallable} beans, so the {@code /connect} matcher recognises the URL.
     */
    @BeforeEach
    void createMockMvc() {
        ApplicationConfiguration configuration = mock(ApplicationConfiguration.class);
        when(configuration.getMode()).thenReturn(Mode.PRODUCTION_PRECOMPILED_BUNDLE);
        when(configuration.isProductionMode()).thenReturn(true);
        context.getServletContext().setAttribute(ApplicationConfiguration.class.getName(), configuration);
        context.getBean(EndpointController.class).registerEndpoints();
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
    }

    @Test
    void aUserCannotCountUsers() throws Exception {
        assertRefusedByTheEndpoint(call(user(), "UserService", "count", "{\"filter\":null}"));
    }

    @Test
    void anAdminCountsUsers() throws Exception {
        MockHttpServletResponse response = call(admin(), "UserService", "count", "{\"filter\":null}");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(Long.parseLong(response.getContentAsString())).isGreaterThanOrEqualTo(2L);
    }

    @Test
    void aUserCannotSaveASetting() throws Exception {
        assertRefusedByTheEndpoint(call(user(), "SettingService", "save", UNKNOWN_SETTING));
    }

    /** Admitted: the refusal is the service's own, naming the key, not the role check. */
    @Test
    void anAdminReachesTheSettingService() throws Exception {
        MockHttpServletResponse response = call(admin(), "SettingService", "save", UNKNOWN_SETTING);

        assertThat(response.getStatus()).isNotIn(401, 403);
        assertThat(response.getContentAsString()).contains("Unknown setting no.such.setting");
    }

    /**
     * 403 from Hilla's own access check, which answers with this message; the filter chain's
     * refusal has an empty body, so the message proves the request got past it.
     */
    private static void assertRefusedByTheEndpoint(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("Access denied");
    }

    private MockHttpServletResponse call(MockHttpSession session, String service, String method, String body) throws Exception {
        CsrfToken token = csrfTokenOf(session);
        return mvc.perform(post("/connect/" + service + "/" + method).session(session)
                        .header(token.getHeaderName(), token.getToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn().getResponse();
    }

    /** The masked per-request token, as Vaadin writes it into the page's {@code _csrf} meta tag. */
    private CsrfToken csrfTokenOf(MockHttpSession session) throws Exception {
        var request = mvc.perform(get("/api/files/image/987654321.png").session(session)).andReturn().getRequest();
        CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        assertThat(token).isNotNull();
        token.getToken();
        return token;
    }

    private static MockHttpSession user() {
        return sessionOf("user", "ROLE_USER");
    }

    private static MockHttpSession admin() {
        return sessionOf("admin", "ROLE_USER", "ROLE_ADMIN");
    }

    private static MockHttpSession sessionOf(String username, String... authorities) {
        var principal = new org.springframework.security.core.userdetails.User(username, "n/a", AuthorityUtils.createAuthorityList(authorities));
        var authentication = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(authentication));
        return session;
    }
}
