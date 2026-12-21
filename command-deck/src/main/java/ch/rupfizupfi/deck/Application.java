package ch.rupfizupfi.deck;

import ch.rupfizupfi.deck.testrunner.BootDeEnergizer;
import com.vaadin.flow.component.dependency.StyleSheet;
import com.vaadin.flow.component.page.AppShellConfigurator;
import com.vaadin.flow.component.page.ColorScheme;
import com.vaadin.flow.theme.Theme;
import com.vaadin.flow.theme.lumo.Lumo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@Theme("breaktest-command-deck")
@ColorScheme(ColorScheme.Value.DARK)
// Vaadin 25 loads every Lumo module automatically except the utility classes.
@StyleSheet(Lumo.UTILITY_STYLESHEET)
public class Application implements AppShellConfigurator {

    public static void main(String[] args) {
        application().run(args);
    }

    /** The deck as {@link #main} runs it, for a test of its wiring. */
    static SpringApplication application() {
        SpringApplication application = new SpringApplication(Application.class);
        application.addListeners(new BootDeEnergizer.FailedBootHold());
        return application;
    }
}
