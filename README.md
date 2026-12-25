# oms-core

Shared kernel of the OMS: typed ids, `AggregateRoot`, `Money`/`Address`, exceptions and `GlobalExceptionHandler`,
`@UseCase`/`@WebAdapter`/`@PersistenceAdapter`, MDC logging (`com.dotran.oms.core.logging`), `X-Request-Id` on outbound
HTTP and a service's own token (`rest.client`), the outbox payload decoder (`message`), access-token checks (`security`, ADR 0008), S3, Excel
import template.
Architecture and rules: [oms-workspace](https://github.com/domt97/oms-workspace) (ADR 0005 for versioning).

## How services use it

- **CI and releases** use the version pinned in each service's `gradle.properties` (`coreVersion`), downloaded from
  GitHub Packages (`com.dotran.oms:oms-core`). A service picks up an oms-core change only when it bumps `coreVersion`.
- **Locally**, when `../oms-core` exists next to a service (the `oms-workspace/repos` layout), Gradle uses it as a
  composite build instead and `coreVersion` is ignored; the build log then says "oms-core: using the local ../oms-core".
  To build exactly what CI builds, move `../oms-core` aside (and have a token, below).
- Building a service **without** `../oms-core` needs a GitHub token to read the package (GitHub Packages Maven always
  requires one): a classic personal access token with only `read:packages`, in `~/.gradle/gradle.properties`:
  ```properties
  gpr.user=<github user>
  gpr.key=<token>
  ```
  Set both (otherwise a `GITHUB_TOKEN` environment variable may be used and rejected). Never commit it.

## Security (access tokens, ADR 0008)

`com.dotran.oms.core.security` checks the identity provider's tokens. Nothing in it is a Spring bean, and Spring Security
is `compileOnly`: a service without it is not affected. A service that uses it:

1. Adds `org.springframework.boot:spring-boot-starter-oauth2-resource-server` and excludes
   `UserDetailsServiceAutoConfiguration` (`@SpringBootApplication(exclude = ...)`): security chain beans alone do not
   make it back off, and it would log a generated password.
2. Declares its `SecurityConfig`:
   ```java
   @Bean @ConfigurationProperties("oms.security")
   OmsSecurityProperties omsSecurityProperties() { return new OmsSecurityProperties(); }

   @Bean OmsSecurity omsSecurity(OmsSecurityProperties props, MeterRegistry meters) {
       return OmsSecurity.builder(props)
               .denialListener((reason, method, path) -> meters.counter("order.security.denied", "reason", reason.name()).increment())
               .build();                       // validates the settings; the signing keys are built here, fetched on first use
   }

   @Bean @ConfigurationProperties("app.security")     // always this prefix: the messages name it
   InternalAccess internalAccess() { return new InternalAccess(); }

   @Bean @Order(1) SecurityFilterChain internal(HttpSecurity http, OmsSecurity s, InternalAccess a) throws Exception {
       return s.internalChain(http, a);        // without endpoints under /internal: s.internalChain(http)
   }
   @Bean @Order(2) SecurityFilterChain v1(HttpSecurity http, OmsSecurity s) throws Exception { return s.v1Chain(http); }
   @Bean @Order(3) SecurityFilterChain other(HttpSecurity http, OmsSecurity s) throws Exception {
       return s.otherChain(http, rules -> { });   // the service's own extra rules, never anyRequest()
   }
   ```
   and registers `omsSecurity.currentUserResolver()` in a `WebMvcConfigurer#addArgumentResolvers` to use
   `@CurrentUser UserId` in controllers; for a customer's own endpoints `omsSecurity.currentCustomerResolver()` and
   `@CurrentCustomer CustomerId`, always as the first parameter (401 without a user, 403 for a `sub` that is not a UUID).
3. Sets `oms.security.issuer-uri` and `jwk-set-uri` (required), and the paths:

| Setting | Default | Meaning |
|---------|---------|---------|
| `v1-mode` | `ENFORCE` | `/v1/**` needs a user token (audience `oms-api`, a valid `sub`). `OPTIONAL`: no token passes as anonymous, a sent token must be valid; logged as a WARN at startup |
| `internal-mode` | `ENFORCE` | `/internal/**` needs a service token (audience `oms-internal`). `OPEN`: as `OPTIONAL`, WARN at startup |
| `anonymous-paths`, `authenticated-paths` | empty | `/v1/` patterns (`GET /v1/store/stores/**`) open in every mode, or needing a token in every mode |
| `role-paths` | empty | `{method, pattern, role, client}`: the realm role and, when set, the client (`azp`) a `/v1/` path needs (403 otherwise) |
| `public-docs`, `other-permit-paths` | `false`, empty | Every other path is **denied** unless listed here (API docs only with `public-docs`, local development) |
| `jwks-*` | 1 s connect, 2 s read, 3 s per download, 1 fetch per 30 s, 5 min cache, 1 h outage tolerance | How the signing keys are fetched |

Responses: 401 `UNAUTHENTICATED` (`WWW-Authenticate: Bearer`, or `Bearer error="invalid_token"` for a bad token), 403
`FORBIDDEN`, and 503 `AUTH_UNAVAILABLE` with `Retry-After` when no signing key has ever been loaded (or the last ones are
older than cache + outage tolerance). Each is an `ErrorResponse`, logged once at WARN without the token; the denial
listener gets the reason, the method and the path (never the request or its headers). `userId` is put in the MDC.

**Callers of `/internal`** are named per path; the first matching entry decides, and a path without one is refused (403):

```yaml
app:
  security:
    internal-access:
      - path: POST /internal/v1/store/cart-items      # <GET|POST|PUT|PATCH|DELETE> /internal/..., * is one path segment
        clients: [cart-service]                       # the token's azp, exactly
```

A wrong list stops the start and is named. With `oms.security.internal-mode=OPEN` (the emergency switch) the list is not
applied; a WARN says what would stop the next normal start; only a list that cannot be bound stops every start. Check the committed list in a test: `InternalAccess#validate()`.

**Alert** on `OmsSecurity#keyFetchFailures()` staying above 0 for 5 minutes (failed key fetches since the last success:
the identity provider does not answer this instance, also one that never loaded a key; it stays above 0 until the next
fetch, which happens only on demand) and on denials with reason `KEYS_UNAVAILABLE`.
`OmsSecurity#keysAge()` is information only: keys are fetched on demand, so it also grows on an idle instance.

**Signing keys** are fetched at most once per 30 s per instance, whatever the cause, and only on demand. Requests that have
usable keys never wait for a fetch. A token signed with a key the instance has not fetched yet gets 401 until its next
allowed fetch, so **rotate keys in Keycloak like this**: add the new key at a lower priority than the active one (it is
published but does not sign), wait at least 10 minutes (cache + one fetch interval), then raise its priority; keep the
old key enabled (passive) for at least the access-token lifespan before disabling it. Done this way, a rotation causes no
401.

## Service token (calls to another service's `/internal`)

`com.dotran.oms.core.rest.client.ServiceTokenClient` fetches a service's own token (client credentials, audience
`oms-internal`, ADR 0008) and keeps it until it ends. It is not a Spring bean: its settings are required, and every service
scans `com.dotran.oms`. A service that needs it:

1. Has its own client at the identity provider (audience `oms-internal`), and is named in the called service's list of
   internal clients.
2. Declares **one** instance:
   ```java
   @Bean @ConfigurationProperties("app.clients.service-token")
   ServiceTokenProperties serviceTokenProperties() { return new ServiceTokenProperties(); }

   @Bean ServiceTokenClient serviceTokenClient(ServiceTokenProperties props, Clock clock, MeterRegistry meters) {
       return new ServiceTokenClient(props, clock, reason ->
               meters.counter("cart.service.token.failures", "reason", reason.name()).increment());   // validates the settings
   }
   ```
   The service provides the `Clock` bean; oms-core has none.
3. Asks for a token before each call and reports a 401:
   ```java
   Optional<String> token = serviceToken.token(timeLeft);   // empty: do not call, the token could not be had
   // ... call with "Authorization: Bearer <token>"; the called service answers 401:
   serviceToken.refused(token.get());
   ```
   After `refused`, `token()` may return the same token (one younger than `retry-pause`): repeat the call only when it
   differs.

| Setting (`app.clients.service-token.`) | Default | Meaning |
|---------|---------|---------|
| `client-id`, `client-secret`, `uri` | required | The service's client and the token endpoint. A missing or wrong value stops the startup; the message names the setting, never a value |
| `connect-timeout` | 1 s | |
| `call-timeout` | 2 s | One fetch as a whole; the caller's time left can make it shorter |
| `retry-pause` | 0 | After a failed fetch without a held token nobody asks again for this long: callers get "no token" at once, without a log line or a report. Also: a token fetched less than this ago is kept when a service refuses it. 0 = every call tries again |

- **Set `retry-pause` when requests of users fetch the token** (5 s is a good value), and then keep `call-timeout` **below the time the
  callers bring**. A fetch without an answer starts the pause only when it had the whole `call-timeout`; otherwise it says something
  about the caller's time, not about the identity provider.
- While a valid token is held it is always given out. Its renewal starts 30 s before its end; after a failed renewal the
  next is tried 5 s later, whatever `retry-pause` says.
- **Alert** on failures with reason `REFUSED` (a wrong secret or client: needs a person), and on `UNAVAILABLE` that does not
  stop. With `retry-pause` set, a failing identity provider causes at most one report per pause and instance, as long as
  callers bring more than `call-timeout`. Failed renewals of a held token report every 5 s at most.
- **Logs:** the client logs the status or the class of the error, never the answer, a token or the secret. The startup stops
  when the JDK HTTP client's own logging is on (`jdk.httpclient.HttpClient.log` or
  `jdk.internal.httpclient.debug`). The token of *your* call is yours to protect: keep
  `sun.net.www.protocol.http.HttpURLConnection` and `org.springframework.web.client` at INFO.

## Releasing

Releases are continuous: **the version in `gradle.properties` is the version `master` releases.**

1. In the PR that should produce a release, bump `version` (semver, below), e.g. `1.1.0` → `1.2.0`. The PR's
   `release-version` check says what merging will release, warns when code changes without a bump, and fails for a
   version that is already released or lower than the current one.
2. Merge into `master`. `publish.yml` runs: if there is no tag `v1.2.0` yet it tests, publishes `1.2.0` to GitHub
   Packages and then creates the tag `v1.2.0` with a GitHub Release (the tag comes last: a tag means fully released).
   Nothing to type; a merge without a bump releases nothing.
3. In each service that needs the change: bump `coreVersion=1.2.0` in a PR into `develop`.

If a Publish run fails, **re-run that run** (it keeps its commit). If the version is already completely on GitHub Packages
(only the tag step failed), the re-run just creates the missing tag, on the commit recorded in the POM (`oms.commit`).
Runs go one at a time and GitHub keeps only the newest waiting run: after quick merges a run can show "cancelled"; the
next run releases whatever version `master` then has, so if two merges bumped twice, the skipped number is simply never
released. A tag `vX.Y.Z` is only ever created by `publish.yml`; a released tag whose package is missing fails the run.
`publish.yml` runs only for `master`, also when started by hand. A published version can never be changed.

**Pre-release for a cross-repo change** (service PR needs an unmerged oms-core change): the repository owner tags the
oms-core branch `v1.2.0-rc.1` (`git tag v1.2.0-rc.1 && git push origin v1.2.0-rc.1`; `release.yml` publishes it), pins it
in the service PR to get CI feedback (the service's `core-pin` check stays red: an rc is never merged), then merges oms-core
with `version=1.2.0` (published by `publish.yml`) and pins that. An rc is published from unreviewed branch code and never
goes away; use it only for branches with an open PR. `release.yml` ignores rc tags pushed by anyone but the
repository owner and refuses an rc for a version that is already released.

`publish` refuses to run outside these workflows or for a non-release version.

### Versioning (semver)

| Bump | When |
|------|------|
| **MAJOR** | A public type, method or config key removed or renamed; a signature changed; behaviour services must adapt to (exception → status mapping, MDC keys, validation that can fail startup); Java, Spring Boot or BOM baseline bump (the AWS SDK BOM is published as a platform and can raise a service's SDK version) |
| **MINOR** | New API or config with safe defaults |
| **PATCH** | Fixes only, no API change |

Exception: **1.1.0** removed `PagedResult.of(Page…)` without a MAJOR bump, by the owner's decision (replacements:
`PageUtils.toPagedResult(Page)` and `PageUtils.toPagedResult(Page, Function)`). No service used it by then except
stores-service, which moved in the same change.

Exception: **1.3.0** reserves the MDC key `userId` (any configuration of it now fails startup) without a MAJOR bump, by
the owner's decision: no service configures `userId`, so no service can fail. Everything else in 1.3.0 is new API with
safe defaults.

oms-core has one line of development (`master`); there are no backport branches.

### A release that failed half-way

If the publish step failed after some files were uploaded, the version is broken and cannot be re-published (409);
`publish.yml` then fails and names the missing file instead of tagging it.
Delete that version in the repository's **Packages** page (allowed for public packages with few downloads), or bump
`version` to the next patch. Never move or re-use a tag. If a service build still says the version cannot be found after the release
is green, re-run it with `--refresh-dependencies` (Gradle may have cached the miss).

## Build

```bash
./gradlew test
./gradlew generatePomFileForMavenJavaPublication generateMetadataFileForMavenJavaPublication sourcesJar   # inspect build/publications
```
