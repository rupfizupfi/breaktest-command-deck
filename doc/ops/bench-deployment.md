# Running the deck natively on the bench

## Purpose

**This is how the deck is deployed.** The hardware controller is a Windows PC
and `command-deck` runs natively on it. Both driver plugins are Windows-only and
the `docker` image is Linux, so a containerised deck cannot drive the bench
([`dev/backend/driver-jars.md`](../dev/backend/driver-jars.md#both-drivers-are-windows-only-and-that-decides-the-deployment)).
A serial rewrite for a Linux host was declined and is a recorded future option in
[`../decisions.md`](../decisions.md#bench-platform-windows-native-owner-2026-08-30).
The `docker` deck profile is for **tests and simulations**, with no driver in the
image ([`docker-and-profiles.md`](docker-and-profiles.md)).

**There is no `bench` properties file.** What differs between a bench run and the
container — a keystore path, a JDBC URL, the hardware mode — is an environment
variable; a third properties file would be a near-duplicate per module, against
OQ-4. `spring.profiles.group.bench=docker` makes `SPRING_PROFILES_ACTIVE=bench`
activate `docker` as well.

**`bench` is also the simulation guard's marker.** `HardwareModeCheck` refuses a
simulator when `bench` is active, so a bench must be started as `bench` — which
`run-bench.ps1` always does — never as plain `docker`. See
[below](#why-simulation-cannot-happen-here-by-accident).

## Contents

- [What the launcher does](#what-the-launcher-does)
- [Environment](#environment)
- [Drivers](#drivers)
- [Boot with the database unreachable](#boot-with-the-database-unreachable)
- [Why simulation cannot happen here by accident](#why-simulation-cannot-happen-here-by-accident)

## What the launcher does

`script/run-bench.ps1` is the bench equivalent of the container entrypoint
(`cms/src/docker/bin/startup.sh`) and mirrors it: self-sign a keystore if absent, read the database password from a file, then launch. It also
creates the drivers directory and prints the resolved database URL without
credentials, so a URL pointing at a reachable-but-wrong database is visible.

The bench's settings live in one gitignored file, `.secrets/bench.env`: copy
[`script/bench.env.example`](../../script/bench.env.example) and fill it in. Build the jar first (the
launcher does not; in PowerShell the `-P` argument needs quotes, or it is split at the dot), then
start:

```powershell
./gradlew :command-deck:bootJar "-Pvaadin.productionMode=true"
./script/run-bench.ps1
```

The same file serves a run from the IDE: `application-bench.properties` imports it
(`spring.config.import`, located through `DECK_ENV_FILE`, which `bootRun` and the launcher both set
to the repo's copy), so an IDE run configuration for `:command-deck:bootRun` only needs
`SPRING_PROFILES_ACTIVE=bench`. That is `bootRun`, Vaadin dev mode, for debugging, not operation.
The file is read as Java properties: write paths with `/`, since a backslash is an escape; the
launcher refuses one rather than read the file differently from Spring.

## Environment

Each value is taken from, first hit wins: the launcher parameter, an environment variable already
set in the shell, then `.secrets/bench.env` (`-EnvFile` to use another file).

| Variable / parameter | Default | Notes |
|---|---|---|
| `DB_URL` | none — **required** | The cloud Postgres. No local fallback on the bench: a deck that quietly wrote results to the wrong database is worse than one that refuses to start. The host is set here only, never in code or docs. A link lost mid-run lets the run finish and its status lands when the link is back; a graceful stop gives a pending write one more attempt within 2 s. Add pgjdbc's `socketTimeout=<seconds>` and `tcpKeepAlive=true` so a write hung on a dead link fails and is retried instead of blocking every later one: append `?socketTimeout=<seconds>&tcpKeepAlive=true` to a URL with no parameters yet, or `&socketTimeout=<seconds>&tcpKeepAlive=true` when it already has some. The timeout must be longer than the longest boot-time query, because Flyway's migrations and the schema validation run on the same `DB_URL`; one that is too short stops the deck booting (OQ-61, [known limits](docker-and-profiles.md#known-limits)). |
| `DB_PASSWORD` | none — **required** unless `DB_PASSWORD_FILE` | Normally in `bench.env`. |
| `DB_PASSWORD_FILE` | none | File containing the password, matching the container's secret convention; beats `DB_PASSWORD` when set. |
| `KEY_STORE_PATH` | `%USERPROFILE%\keystore\rupfizupfi.p12` | Self-signed if absent — the intended operating mode on a trusted local network. A run from the IDE has no such default (it would get the container path): set it in `bench.env`. |
| `KEY_STORE_PASSWORD` | none — resolved, see below | First hit wins: `-KeyStorePassword` / `KEY_STORE_PASSWORD`, then the file `<keystore>.password` beside the keystore (`rupfizupfi.p12.password`). Only when a **new** keystore is about to be created and neither exists, the launcher generates a random 24-character password and saves it to that file, readable by the current user only (`icacls`, inheritance removed), then self-signs with it. An existing keystore with no password available stops the launcher. There is no built-in default, as in `startup.sh`. |
| `LOADER_PATH` | set by the launcher from `-DriversPath` | Where the driver plugins are loaded from. |

**Upgrading from the old `changeit` default.** A keystore created by an earlier launcher has the password
`changeit` and no `.password` file, so the first start now stops with a message naming the sources. One-time fix:
either set `KEY_STORE_PASSWORD=changeit` for the launch, or write `changeit` into `%USERPROFILE%\keystore\rupfizupfi.p12.password`;
or delete the keystore and let the launcher regenerate it with a random password (clients then see a new certificate).

## Drivers

Put `dscusb.jar` and `usbmodbus.jar` in the launcher's `-DriversPath`
(`drivers/` by default). Both are needed: `deck.hardware.mode=real` requires both
provider beans and refuses startup naming whichever is missing — it never falls
back to a simulator.

Swapping a driver is a file copy and a restart. The boot jar contains none, and
each plugin verifies at startup that it was built against a compatible contract
version; see
[`dev/backend/driver-jars.md`](../dev/backend/driver-jars.md#the-jar-on-the-machine-is-checked-at-startup).

## Boot with the database unreachable

With `DB_URL` unreachable the deck refuses to start (no local fallback, OQ-61): Flyway and the schema
validation fail before the application is ready. The drive is still de-energized on the way: the boot
de-energize starts before the first database connection and a failed boot waits up to 15 s for it
(BL-249). If it has not finished by then the log says `USE THE PHYSICAL E-STOP` - the drive does not
stop by itself when the deck is gone (OQ-85). A link that answers slowly or not at all stalls the
boot at Flyway instead - until Hikari's 30 s connection timeout fails it, or for good if a query hangs
on an open connection, since no socket timeout is set - but the de-energize has already started and
does not wait on it. Not yet tried on the bench: start with an unreachable `DB_URL` while the drive
is enabled under LOCAL, and expect the stop in the log before the boot fails.

A link that drops after the schema validation holds back the sweep of interrupted runs, and Starts
are refused as "bench still initialising" meanwhile. A failing query is retried with 170 s of pauses,
each attempt waiting up to the 30 s connection timeout, so up to about 6 min; a hung query is never
retried and keeps Starts refused until the deck is restarted
([`safety-and-recovery.md`](../dev/backend/safety-and-recovery.md#state-machine-and-persistence)).

## Why simulation cannot happen here by accident

`HardwareModeCheck` allowlists the profiles a simulator may run under
(`SIMULATION_PROFILES` = `dev`, `docker`) rather than blocklisting the deployment
profile, and permits simulation only when **every** effective profile is on the
list. A bench run activates `bench` *and* `docker`; `bench` is not on the list, so
simulation is refused, while the container's plain `[docker]` may simulate. So is
`dev,bench`, and so is any profile not on the list.

`bench` is the marker that says this JVM can reach the machine.
`HardwareModeCheckTest` pins it, and fails if `bench` is added to the allowlist. Rationale:
[`dev/modules/spring-boot-setup.md`](../dev/modules/spring-boot-setup.md#hardware-mode).
