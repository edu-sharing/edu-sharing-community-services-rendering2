# service — CLAUDE.md

Module-local guidance. The repo-root [`../CLAUDE.md`](../CLAUDE.md) covers build commands,
versioning, Jackson 3 / Kotlin conventions, and the Redis-prefix warnings — they apply here
and are not repeated.

## What this module is
The main rendering service: a **role-based, plugin-style** Spring Boot 4.1.2 app
(Kotlin 2.4, Java 21). It accepts signed render requests from edu-sharing repositories,
dispatches them to a content-type module (image, video, document, H5P, …), runs conversions
synchronously or as async jobs, stores results in S3, and serves the assets.

Package root: `org.edu_sharing.rendering` under `src/main/kotlin/org/edu_sharing/rendering/`.

## Package layout
| Package | Responsibility |
|---|---|
| `core` | Central request/response DTOs, exception handling (`ApiExceptionHandler`, `PublicApiException`, `ObjectTypeNotSupportedException`, …), ping. `core/annotation/` holds the role conditionals. |
| `modules` | The plugin system. `ModuleRegistry`, `ConversionModule`/`RenderModule` interfaces, `ModuleTypeMapper`/`ModuleTypeDefinition`, `ConverterWebServiceCaller`, plus one subpackage per content type: `image`, `av/{audio,video}`, `document`, `h5p`, `jupyter`, `binder`, `moodle`, `onyx`, `sodix`, `ddb`, `eduhtml`, `noConversion`. |
| `renderingJob` | Async jobs: Mongo `@Document` entities (`RenderingJob`, `SubJob`, statuses), repositories, and the RabbitMQ `queue/` config + receivers. Also `AdminJobController` (admin job stats/list/delete). |
| `edusharingRepo` | Repository registration, public-key fetch, metadata, content transfer, encryption; admin/tracking controllers (`AdminController`, `AdminStorageController`). |
| `storage` | S3 (AWS SDK v2) + bucket strategies (per-customer, per-media-type, external bucket — selected by `@ConditionalOn…` annotations). Health indicator. |
| `security` | JWT (`AuthTokenFilter`, `JwtUtils`), node-permission session repositories, `SecurityConfig` (dual filter chains for `/public/**` and `/admin/**`), CORS. |
| `asset` | `AssetController` (download/stream, HTTP Range support, CSP headers), `AssetService`; `AdminAssetController` (tracking-driven admin asset listing/deletion). |
| `cacheCleaner` | Scheduled threshold-based cleanup of cached renderings. A scope is a bucket **or** lumi's per-package H5P library cache (`StorageScopeKind`) — either exceeding its upper threshold triggers a cleanup, sized by `binarySize` or `librarySize` respectively. |
| `config` | `AppInfo`, `RedisConfig` + the two Redis property classes, `MongoConfig`, `SessionConfig`, `SchedulingConfig`, `SpringDocConfig`, `SpringConfig`. |

## Module plugin architecture
`ModuleRegistry` indexes every registered module's `ModuleTypeDefinition` and resolves the
handler for a node in this **fallback order** (`getRenderModule`):

```
wwwUrl needle (per repo, WwwUrlMatchingModule)   // ccm:wwwurl contains the repo's needle, module activated + passes filter
  ?: modulesByType[type]                         // node.mediatype
  ?: modulesByRemoteRepositoryType[…]            // node.remote.repository.repositoryType
  ?: modulesByReplicationSource[…]               // ccm:replicationsource
  ?: modulesByResourceType[…]                    // ccm:ccressourcetype
  ?: fallbackModulesByResourceType[…]            // same key, only if the primary is missing/filtered out
  ?: moduleByMimeType[mimeType]                   // exact "prefix/suffix"
  ?: modulesByMimeTypePrefix[mimeType.before("/")]// e.g. "image", "video"
  ?: throw ObjectTypeNotSupportedException()
```

Every step goes through the caller's module filter (`RenderDataService`: `ModulePermissionService.hasModuleAccess`,
i.e. an optional module counts only while it is in the repo's `optionalModules`).
`ModuleTypeMapper.fallbackModuleTypeAssociations()` (resource type keys only) declares the fallbacks. The one
user is **SCORM → eduhtml** (KUNIGRAZ-8, legacy `ESModule::setModuleByResource`): `ADL SCORM` / `IMS Common Cartridge`
go to `SCORM` (Moodle) when it is activated for the repo, otherwise to `EDUHTML`, which needs to be activated itself
(it is optional too; with neither, dispatch falls through to the mimetype). `ModuleInfoController` lists a fallback
entry only where no available module claims the same key, because the frontend's `ModuleInfoService` keeps one
module per key (`Map.set`, last wins). The entry page comes from `EduHtmlService.resolveMainEntity`: a SCORM node with the
subtype `articulate storyline` (`ccm:ccresourcesubtype`) gets `story.html`, otherwise `ccm:ccressourcemainentity`
applies, otherwise `index.html`, `index.htm`, `story.html`. `EduHtmlService` reuses only active jobs of its own module, so
(de)activating SCORM never hands out the other module's job. The eduhtml rendering left over in S3 is removed by the cache cleaner.

`WwwUrlMatchingModule` is a dispatch kind for modules whose trigger is configured per repository and so cannot be a
static `ModuleTypeDefinition`. The one implementation is `UNITUBE` (`modules/unitube`, optional): per-repo credentials
`needle` (required; blank never matches) and `portalUrl` (optional). `wwwUrlNeedle(repoId)` returns the needle only while
the module is in the repo's `optionalModules` (deactivating keeps credentials, unfiltered callers must not match).
It answers synchronously - no job, no S3: `objectLinks[0].link` is the embed URL (`toEmbedUrl`: a `portal` URL with an
`id` becomes `<portalUrl>?id=<id>`, otherwise unchanged; only http/https is accepted, else
`ObjectTypeNotSupportedException`). The frontend learns the needle from `/public/modules`
(`typeMapping.wwwUrlContains`, filled per repo by `ModuleInfoController`; `portalUrl` is not exposed).

To add a content type: implement `RenderModule` (and `ConversionModule` if it converts),
declare its `ModuleTypeDefinition` (set the discriminator field that matches the dispatch
key you want), and gate it with the right role conditional. Match the structure of an
existing module subpackage (e.g. `modules/image`).

## Role-based conditionals
`app.roles` (default `master,controller,converter,avconverter,job-manager`) controls which
beans are wired. The annotations in `core/annotation/` drive this via SpEL on `app.roles`:
`@ConditionalOnMaster`, `@ConditionalOnController`, `@ConditionalOnConverter`,
`@ConditionalOnJobManager`, `@ConditionalOnMasterOrController`,
`@ConditionalOnMasterAndRegistration`. A deployment can run as a subset of roles; beans for
inactive roles never load. The role tests under `src/test` exercise each role's bean set —
when you add a role-gated bean, extend the matching role test.

## Request / job flow
1. `POST /public/renderdata` — body carries base64 node data signed by the repository.
2. Signature verified against the repository's public key (`edusharingRepo`).
3. `ModuleRegistry` resolves the module; the module returns either **immediate links** or a
   **job id**.
4. Async path: a message goes onto a RabbitMQ queue → `JobReceiver` → the module's sub-job
   receiver runs the conversion → result lands in S3 (`storage`).
5. `RenderingJob`/`SubJob` persist in MongoDB with `WriteConcern.ACKNOWLEDGED`, optimistic
   `@Version`, and a TTL index (8 days); less-critical writes use a weaker write concern
   (`MongoConfig` `WriteConcernResolver`).

### Robustness of the job flow (RENDER-178)
- **Publish failures** — every module publishes its job-bound messages through `JobMessagePublisher`; a publish
  exception, a broker nack or an unroutable return (mapped back via `JobCorrelationData` in `QueueConfig`'s confirm
  callback) is compensated instead of leaving a QUEUED job nobody will pick up. Two variants:
  - `publishForJob` - the message starts a whole main job (MainJobCreationService, Binder upload, Sodix, Omega, DDB,
    Onyx, Moodle, EduHtml, H5P lookup). The main job is set FAILED (atomic `failIfActive`: only while QUEUED or
    PROCESSING, so an already terminal job is never overwritten), which also frees the `activeJobPerNodeHash` entry.
  - `publishForSubJobs` - the message only stands for some sub-jobs of a main job (image/document/jupyter/video/audio;
    several messages per main job, the image module sends one message for all its quality sub-jobs; H5P lookup ->
    import hand-over). Failing the whole main job would be too coarse, so only those sub-jobs are set FAILED
    (`failIfQueued`, `GENERIC_CONVERSION_ERROR`, only while still QUEUED) and the main job is resolved by the
    module's `processMainJob` (`MainJobLogic`; may yield FAILED, PARTIALLY_FAILED or keep waiting). It takes an
    optional `MessagePostProcessor` (AV priority).
  A synchronous exception is rethrown to the caller after compensation (inside `JobReceiver` it ends in its failure
  path; `H5pLookupReceiver` catches it, because the publisher has already resolved the job). Nack/unroutable run
  asynchronously on a virtual thread and never throw.
  Deliberately NOT routed through the publisher: `CorsSyncService` / `RegistrationCacheBroadcaster` (broadcasts
  without a persisted job - nothing to fail) and the optional Binder preview message in
  `BinderService.createPreviewSubJob` (best effort: a lost message only fails the preview sub-job, as
  `BinderMainJobLogic` finishes the job when only that one fails, and must not fail the already enqueued upload).
- **`JobReceiver` failure path** never throws out of the listener: FAILED is saved, retried once via targeted updates;
  if that also fails the job stays PROCESSING without sub-jobs and `StaleJobReaper` pass 4 resolves it after
  `app.jobreaper.max-main-job-setup-time` (default PT1H, must exceed the longest source download).
- **Redelivery idempotency** — the standard receivers (image/av/document/jupyter via `AbstractReceiver`) skip terminal
  sub-jobs (and only re-resolve the main job via the idempotent `processMainJob`); a sub-job left PROCESSING by a dead
  delivery is deliberately restarted.
- **Orphaned temp files** - every job-bound temp file is created through `utils/JobTempFiles` (prefix `rendering-`).
  `TempFileSweeper` (all roles, `ApplicationRunner`) removes, once at startup only, REGULAR files with that prefix
  directly in `java.io.tmpdir` older than `app.temp.cleanup.stale-file-age` (default PT6H; must exceed the longest job,
  e.g. `app.converter.av.conversionTimeout`); directories (`hsperfdata_*`, `tomcat.*`) and foreign names are never
  touched. Needed because the Helm `/tmp` emptyDir survives a container restart. Files of earlier versions (no prefix)
  are not recognised. Create new temp files only through `JobTempFiles`.
- **Ack locks** - `AsyncAckDispatcher` keeps its per-channel ack lock in a synchronized `WeakHashMap`: a channel dropped
  after a reconnect takes its entry with it (no growth); the per-channel serialization is unchanged.
- **ShedLock keep-alive** - `ShedLockConfig` wraps the `MongoLockProvider` in ShedLock's `KeepAliveLockProvider`
  (`net.javacrumbs.shedlock.support`): a running task's lock is extended every `lockAtMostFor / 2` on a dedicated 2-thread
  daemon executor (not the shared `taskScheduler`), so a long CacheCleaner/StaleJobReaper run keeps its lock;
  a dead JVM stops extending, so `lockAtMostFor` stays the crash protection. Constraint: every `lockAtMostFor` must be
  >= 30 s (the wrapper throws otherwise) - keep that in mind for new `@SchedulerLock`s. A pod shutdown cancels the
  extension of a still running task.
- **H5P upload answer** - parsed via `RemoteResponseParser`; an empty/HTML/null/error-object 2xx body yields a readable
  `IllegalStateException` (no HTTP status in the cause chain, so `H5pImportFailure` maps it to `GENERIC_CONVERSION_ERROR`).

### Error messages of a failed sub-job
`SubJob.errorMessage` is not text for the user but a **translation key of the repository UI**
(`ErrorStrings`, `RENDERING.ERROR.*`); most modules set `GENERIC_CONVERSION_ERROR`. A new key therefore needs
its translations in the **repository frontend** (`Frontend/src/assets/i18n/common/{de,en}.json`, section
`RENDERING.ERROR`) - this repo does not contain them. The frontend library
(`rendering2-frontend`) holds no texts and is deliberately left alone: its error module shows the heading plus
`translate(<message>)`, so a key without a text appears raw (`RENDERING.ERROR.SOMETHING`), while the plain-text
messages that Moodle, Sodix and Omega pass through are shown as they are. Do not "fix" that by hiding untranslated
messages - it would hide those too.

A failure is shown from the **main job's** `errorMessage` (`JobInfoReply.userMessage`): a failed sub-job is left out
of the job info and `MainJobLogic` only aggregates the status. A module that wants the user to see its message has
to set `jobEntry.errorMessage` too, as Moodle and the H5P import do. The H5P import is the one module that tells the user more (`H5pImportFailure`): lumi answers a package it
rejects with a status that says whose fault it is, and the service maps it -

| lumi status | key | meaning |
|---|---|---|
| 413 | `H5P_PACKAGE_TOO_LARGE` | the package exceeds a size limit (unpacked size or a single file) |
| 400, 422 | `H5P_PACKAGE_NOT_A_ZIP` | the body's `errorId` is `unable-to-unzip` |
| 400, 422 | `H5P_PACKAGE_MISSING_LIBRARY` | all findings are `missing-required-library` |
| 400, 422 | `H5P_PACKAGE_FILE_TYPE_NOT_ALLOWED` | all findings are `not-in-whitelist` |
| 400, 422 | `H5P_PACKAGE_INVALID` | everything else: mixed or other findings (a broken `h5p.json`, ...), none, or a body that is not JSON (older lumi) |
| anything else (500/503/504/507, timeout, connection error) | `GENERIC_CONVERSION_ERROR` | operational: the user cannot act on it, the details go to the log |

A rejected package is logged at WARN without a stack trace (it is not an error of the system); everything else
at ERROR as before. The statuses and the JSON body are lumi's - see its guide, *Why an import is rejected*.

The keys carry no parameters, so which library or file it was is kept in `SubJob.errorDetail` (free English text,
`H5pImportFailure.detail`, set for every failed import) and shown in the admin job list only. The keys
`H5P_PACKAGE_NOT_A_ZIP`, `H5P_PACKAGE_FILE_TYPE_NOT_ALLOWED` and `H5P_PACKAGE_MISSING_LIBRARY` need de/en texts
in the repository frontend.

### Moodle / SCORM course versioning
The Moodle plugin (`local_edusharing_webservice`, separate repo) keys a restored course by `course.idnumber =
<nodeId>_<hash>` (`node.content.hash`, a 32-bit hashCode). `MoodleUploadService` therefore sends `hash` next to `nodeId`
(the original's id for collection references - `storageNodeId()`). Moodle rejects parameters a function does not
declare (errorcode `invalidparameter`, before anything runs), so against a plugin older than 11.0.9 the call is
repeated **without** `hash` (one WARN per pod and Moodle) - keep that fallback, it makes the upgrade order of service
and plugin irrelevant. The plugin adopts a pre-versioning course (`idnumber = nodeId`) on its first call with a hash
instead of importing it again.

### Quota metrics and alarms
All quotas are **soft**: nothing refuses a request because a bucket, a repository or lumi's H5P library cache is over
its quota. The `CacheCleaner` frees them on a schedule - and when it cannot keep up (it does not run, it fails, the
quota is too small for what is rendered) the only symptom would be a volume that runs full. So exceeding a quota is
**logged and exported**, and meant to be alarmed on (`StorageQuotaMetrics`, master only):

- **Log** (each cleaner run): `WARN Quota exceeded for <repo>/<bucket>: <size> of <quota> (<n>%)` above 100 %, and
  `WARN Cleanup of <scope> freed only X of the Y needed ... still over the quota` when a cleanup does not get a scope
  below the lower threshold. The `INFO` line with the usage of every scope is unchanged.
- **Gauges** per scope (tags `repo`, `bucket` - `*` for a repo-wide scope - and `kind` = `bucket` | `library_cache`):
  `rendering_storage_used_bytes`, `rendering_storage_quota_bytes` (0 = none), `rendering_storage_usage_ratio`,
  `rendering_storage_over_quota` (1 while used > quota) and `rendering_storage_over_threshold` (1 while above the
  cleaner's upper threshold - staying at 1 across runs means the cleaner does not keep up).
- **Cleaner**: counters `rendering_cache_cleaner_deleted_entries_total`, `..._freed_bytes_total` and `..._failures_total`
  (tag `kind`), and the gauge `rendering_cache_cleaner_last_run_timestamp_seconds`.

The values are those of the last run (the only time the sizes are collected); after a cleanup they are estimated from
what was freed. lumi exports the same for its own library cache (`lumi_library_cache_*`, see its guide). Suggested alarms:
`rendering_storage_over_quota == 1`, `rendering_storage_over_threshold == 1` for longer than two cleaner intervals,
`time() - rendering_cache_cleaner_last_run_timestamp_seconds` above a few intervals, `increase(..._failures_total[1h]) > 0`.
Not covered: the temp bucket's quota is informational only (never part of the cleaner's scopes).

## Version endpoint (`GET /public/version`)
`VersionController` (`@ConditionalOnController`, `permitAll` in the `publicAPIFilterChain`) returns
`{version, commit, imageTag, buildTime}` (`buildTime` = ISO-8601 instant of the build, from `build-info`'s `time`) for the status report of a registered repository (cve tracking). It verifies the
repository's **app assertion** itself (`RepositoryAppAssertionVerifier`): a compact JWS in the header
`X-Edu-App-Assertion` (not `Authorization`, which the `AuthTokenFilter` would read as a user JWT).
- JOSE header: `alg` `RS256`/`RS384`/`RS512`, `typ` = `edu-app+jwt`, `kid` = RFC 7638 thumbprint of the repository's
  public key; `crit` is refused.
- Claims: `iss` (app id = repoId, selects the key of the registration), `aud` (`app.security.app-assertion.audience`,
  default `rendering-service`), `iat`, `exp` (lifetime at most `app.security.app-assertion.max-lifetime`, default 60 s;
  clock skew `app.security.app-assertion.clock-skew`, default 10 s), `jti` (not checked against replays: short-lived,
  read-only endpoint). No binding to method/path, because ingresses may rewrite the context path.
- The signature goes through `RepositorySignatureVerifier`, so `app.security.allowed-signature-algorithms` applies
  (default `SHA256withRSA,SHA384withRSA,SHA512withRSA`). Verified by hand, not with jjwt: jjwt refuses RSA keys below
  2048 bits, which older repositories may have.
Anything else is a 401. The values come from `BuildInfoService`, i.e. `META-INF/build-info.properties`
(`spring-boot-maven-plugin` goal `build-info`, extra properties `git.commit` from the super pom's git-commit-id-plugin
and `docker.tag`); unresolved `${...}` placeholders are sent as null. The same values are shown in the admin frontend
via `GET /admin/version` (`AdminVersionController`).

## Admin API (`/admin/**`)
Consumed by the [`admin-frontend`](../admin-frontend/CLAUDE.md) SPA. All admin controllers are
`@ConditionalOnMaster` + `@SecurityRequirement("basicAuth")` and live in the
`privateAPIFilterChain` (HTTP-Basic, single `ROLE_ADMIN` user `app.security.adminPassword`,
CSRF off). springdoc groups them under the `administration` OpenAPI group (`/admin/**`); each
controller carries a `@Tag` (`repository`/`jobs`/`assets`/`storage`/`system`) that names the generated
`admin-frontend` client service. That client is generated from a committed snapshot of this
group's spec — `AdminOpenApiContractTest` regenerates/verifies it (see Testing); keep the two
in sync (the CI `verify` stage fails on drift). `SpringDocConfig` registers a Kotlin-aware
swagger `ModelResolver` (Jackson 2 `jackson-module-kotlin`) so non-null Kotlin DTO properties
are emitted as `required` — without it every generated TS field would be optional.
**Every fachlich endpoint is scoped to one `repoId`** (query param) — the UI shows only one
repo at a time. Controllers:
- `AdminStorageController` — `GET /admin/storage/usage` (per-repo bucket usage + quota %; plus one row of `kind` `LIBRARY_CACHE` for lumi's H5P library cache - a volume, not a bucket, so no exact measurement and not part of `totalSize`; present only while lumi runs the per-package cache with a quota and a known size), `POST /admin/storage/cleanup` (runs the `CacheCleaner` for one repo on demand, unlocked).
- `AdminJobController` — `GET /admin/jobs(/stats)`, `DELETE /admin/jobs/{id}` (deletes sub-jobs
  too; the queue self-heals as receivers drop messages without a DB entry).
- `AdminController` — repo registration (existing) + `GET /admin/repository/details`.
- `AdminVersionController` — `GET /admin/version` (build info of the service, `BuildInfoService`; the one admin
  endpoint without repoId, it describes the service itself).
- `AdminAssetController` — **tracking-driven** (the `Tracking` collection has `repoId`; S3 keys
  don't in `byType` mode): list grouped by nodeId, versions, delete single/by-type/all.
  Deletions remove the S3 object **and** the `TrackingEntry` together.

**lumi is only consulted for repositories with the `H5P` optional module** (`H5pRenderModule.MODULE_NAME`): `LumiStorageManager` lists no buckets/quota/storage info and `repository/details` shows no content bucket without it, so deployments without lumi stay quiet. `Rs2StorageManager` is `@Order(HIGHEST_PRECEDENCE)` (lumi is last) in `StorageManagerRegistry`, so lumi's owner check only runs for buckets the service does not own; that check is deliberately not gated on H5P, so lumi content stays routable after H5P was deactivated.

**lumi scope name vs physical location:** lumi reports `contentBucket` plus an optional `contentKeyPrefix` (`GET /edusharing/buckets`). The service identifies lumi's storage by a *scope name* (`LumiBucketInfo.scopeName()`: `contentBucket`, or `"$bucket/$prefix"` without the trailing slash when a prefix is set; `LumiContentManagementService.getContentScope`) - used for the tracking `bucket`, `isBucketOwner`, quota keys, `getAdditionalStorageInfo` and admin rows, so `getBucketManagerByBucketName` keeps routing a shared bucket correctly (rendering entry `shared` -> `Rs2StorageManager`, H5P entry `shared/lumi/content` -> lumi). Bucket + normalized prefix are used only for S3 calls (`H5pUploadService` size, `S3StorageService.getUsedSpace`). Without a prefix the scope name equals the bucket (no migration). `StorageManager.getManagedScopes(repoId)` returns `ManagedScope(name, bucket, keyPrefix)`. `LumiStorageManager` logs a one-time WARN per repo/scope when lumi's scope overlaps the repo's rendering/temp scope (`ExternalBucketScopeValidator.findOverlaps`); lumi without a key prefix in the repo's rendering bucket makes `Rs2StorageManager` claim lumi's H5P entries (and lumi's quota replace the rendering quota), which gets its own dedicated WARN.

## Config gotchas
- `spring.redis.standalone.*` (→ `RedisStandaloneConfigurationProperties`) and
  `spring.redis.cluster.*` (→ `RedisClusterConfigurationProperties`) are **this module's own**
  `@ConfigurationProperties` — not Spring Boot keys. `RedisConfig` picks cluster vs.
  standalone by whether the cluster props bean exists.
- `app.*` binds to `AppInfo` (`@ConfigurationProperties("app")`).
- MongoDB uses Boot 4 `spring.mongodb.*`. Outbound converter hosts:
  `app.lumi.host` (3000), `app.documentConverter.host` (8081), `app.jupyterConverter.host` (9120).
- **Resilience config (typed, defaults in code, all overridable):** `app.mongodb.timeout.*` (`MongoTimeoutProperties`),
  `app.redis.client.*` (`RedisClientProperties`, shared by the standalone and cluster Lettuce client),
  `app.redis.session.configure-action=NO_OP` (managed Redis without `CONFIG`), `app.s3.client.*` / `app.s3.health.*`
  (`S3ClientProperties`/`S3HealthProperties`), `app.scheduling.pool-size` (min 4), and in `application.properties` the
  Rabbit timeouts, the health groups and graceful shutdown. **Health groups:** `liveness` = `livenessState` only (must
  never depend on a subsystem - a restart does not fix Mongo/Redis); `readiness` = `readinessState,mongo,redis`
  (override `management.endpoint.health.group.readiness.include` to drop one). Helm's startup probe therefore also uses
  the liveness path. **Shutdown:** `spring.lifecycle.timeout-per-shutdown-phase` (36m) must stay above
  `QueueConfig`'s 35 min container `shutdownTimeout` and below Helm's `terminationGracePeriod` (2400 s). With
  `spring.rabbitmq.cache.channel.checkout-timeout` set, `cache.channel.size` is a hard cap - keep it above the sum of
  the queue concurrencies. All `MongoTemplate` writes are ACKNOWLEDGED.
- **Repository SDK (OkHttp) timeouts:** `app.repository-http.timeout.{connect,read,write,call}` (`RepositoryHttpTimeoutProperties`,
  defaults 10 s / 30 s / 30 s / 60 s; `0` = none) are applied by `RestClientProvider` and `UserBasedRestClientProvider`
  to every `ApiClient`; the generated client otherwise has no call timeout. A new SDK client factory must call
  `timeouts.applyTo(builder)` too. `CorsSyncService.syncAllowedOriginsWithAllRepositories` isolates failures per
  repository (sanitized WARN log, counter `cors.sync.failures`) so one unreachable repository no longer stalls the
  sync of the others. `ContentTransferService` maps fetch errors through `LogSanitizer` (the signed `authToken` is in
  the request URI that WebClient exceptions embed) - that wrapper drops the original exception type and cause chain.
- **Resilience layer (`core/resilience`, `app.resilience.*`, `ResilienceProperties`):** guards calls to sodix, omega,
  omega-validation, ddb, github and lumi. Retry with jittered backoff only for idempotent GET/HEAD (a 429 with a
  `Retry-After` above `retry.max-retry-after` is not retried; `retry.total-budget` caps one call incl. all attempts and
  must stay below the queue/reaper timeouts). The circuit breaker counts **consecutive** infrastructure failures (5xx,
  connect/reset, timeout - not 4xx) per remote **and pod** (state is not shared across pods); the bulkhead caps in-flight
  calls per remote and pod (keep >= the queue concurrency). Metrics are named `rendering.remote.*`. `enabled=false` makes
  the layer a pass-through; per-remote overrides via `app.resilience.modules.<name>.*`. `app.module.ddb.auth-mode=HEADER`
  keeps the DDB key out of URIs but is unverified against the live API (default `QUERY`).
  - **Breaker semantics and known limits (by design):** it counts **consecutive whole calls after retries** (one
    success resets the streak); there is deliberately no rate window - retry already smooths partial failures, so it
    opens only when several calls in a row fail even after their retries. The state is **per pod and per remote**
    (pod-local trouble should open only there); briefly inconsistent answers between pods during learning and
    recovery are known and bounded by `open-duration`. `HALF_OPEN` admits a single probe call (`half-open-max-calls`),
    so a slow probe prolongs the block. Long timeouts delay learning (a call counts only once it has timed out).
  - **Failure classification (`failure-classification`, per guard):** `DEFAULT` counts 5xx (not 501), connect/reset,
    timeouts and pool wait timeouts; a 4xx is a success. `REACHABILITY_ONLY` counts only connect/reset/timeout and
    HTTP 502/503/504 - a 500/507 is an answer of a reachable remote and resets the streak. Set globally via
    `app.resilience.circuit-breaker.failure-classification` or per guard via `app.resilience.modules.<name>.*`.
  - **Lumi guards:** `lumi` (lookups in `LumiContentManagementService`, retry for GET) is separate from `lumi-proxy`
    (reverse proxy `LumiProxyService`: no retry, bulkhead 256, `open-duration` 10 s, `REACHABILITY_ONLY`, so one broken
    H5P content reloaded by a user cannot open the breaker for all contents; header wait capped by the typed
    `app.lumi.proxy.response-headers-timeout`, default 20 s, `LumiProxyProperties`) and `lumi-upload` (`H5pUploadService`
    POST: no retry, default classification, 15 min budget above the credential `timeout`). The guards only wrap the
    wait for status + headers (`toEntityFlux ... block()`); the body streaming afterwards (`FluxInputStream`) is **not**
    covered - accepted. The built-in profile of a guard lives in `ResilienceProperties.BUILT_IN_MODULE_DEFAULTS`
    (precedence: configured module value, built-in default, global section).
  - **HTTP mapping (`ApiExceptionHandler`, global):** `RemoteModuleUnavailableException` (open breaker, full bulkhead,
    saturated pool) -> 503 with `Retry-After` (remaining breaker time, when known); proxy connection errors -> 502,
    header timeout -> 504 (`ModuleGatewayException`); all with `userMessage` `GENERIC_MODULE_NOT_AVAILABLE`, logged as
    one WARN line without stack trace.
  - **Alerting (Prometheus; Micrometer dots become underscores, counters get `_total`; all with label `module`):**
    - Breaker open for more than a minute: `max by (module) (rendering_remote_circuit_state) == 2` for `1m`
      (`for: 1m`; 0 closed, 1 half-open, 2 open; per pod, so use `max`/`count` over pods as needed).
    - Rejections without contacting the remote: `sum by (module, reason) (rate(rendering_remote_calls_rejected_total[5m])) > 0`
      with `reason` = `circuit_open` (breaker) or `bulkhead_full` (limit too low or remote slow); alert on
      `bulkhead_full` more sharply, it can also signal an undersized bulkhead.
    - Remote in trouble although the breaker is still closed: `sum by (module) (rate(rendering_remote_retries_total[5m])) > 0.5`
      (tune the threshold; only idempotent GET/HEAD calls retry).
    - Optional saturation view: `max by (module) (rendering_remote_calls_inflight)` against the module's
      `max-concurrent-calls`.
- **Converter calls (`ConverterWebServiceCaller`, `app.converter.call.*`, `ConverterCallProperties`):** only transient
  status classes are retried (502/503/504, connection errors, timeouts; a 503 honours `Retry-After` up to
  `max-retry-after`); other 4xx/5xx fail at once. One attempt is bounded by `attempt-timeout` (330 s, above the
  converters' own limits), all attempts plus pauses by `total-budget` (15 min, far below the reaper's 30 min).
- The Welle-1 properties above are all mirrored (with their defaults) in `application.properties`, Helm
  (`configmap-env.yaml` / `values.yaml`) and compose; the mapping is in `../deploy/CLAUDE.md`.
- Per-module node-permission session caching expiry: `app.session.<module>.nodePermissionExpirationTime`.
- **Video resolutions:** `app.converter.video.resolutions` is a plain list (`480,720,1080`, what Helm/compose set);
  the per-height RabbitMQ priority lives apart in `app.converter.video.priorities.<height>` (`VideoConverterConfig`).
  The AV queue is a quorum queue: it orders by the message `priority` over 0-31 (strict since RabbitMQ 4.3) and
  **rejects** an `x-max-priority` argument, so no maximum is declared any more. Every AV message must carry an explicit
  priority (`PriorityPostProcessor` does): a quorum queue counts a message without one as 4.
- **Queue type:** all business queues are quorum queues (`app.queue.<x>.type`, default `quorum`, `classic` per queue).
  The type cannot change on an existing queue (a mismatch answers `406`, swallowed by `mismatchedQueuesFatal=false`, so
  the consumers never start), hence the `_v3` names and the `_v2` entries in `app.queue-migration.legacy-queue-names`.
  Both declarations of a queue (`QueueTopologyConfig.declareArguments` and the `@RabbitListener` `Argument`s) must carry
  the same `x-queue-type`; `QueueDeclarationConsistencyTest` enforces it for every receiver.
- **AV jobs longer than 30 min fail:** `app.converter.av.conversionTimeout` (PT30M) aborts ffmpeg, and RabbitMQ's
  `consumer_timeout` (default 30 min, evaluated by quorum queues only since 4.3) cancels the consumer of an unacked
  delivery and redelivers it. The Helm bundle sets it to 60 min (RabbitMQ chart `config.consumerTimeout`), above the
  reaper's `app.jobreaper.max-process-time.av_job_v3` (45 min). Raise all three together (see `docs/QUEUE_SCALING.md`
  §6). The reaper keys must equal `app.queue.<x>.key` exactly or the override silently does not apply.
- **RabbitMQ listener concurrency is not just `app.queue.<x>.concurrency`.** `DirectMessageListenerContainer`
  only uses `QueueConfig.rabbitConsumerExecutor` to bootstrap consumer registration; each consumer's message
  handling runs on whichever thread the RabbitMQ Java client's own, **connection-wide** `ConsumerWorkService`
  hands it — by default sized from `Runtime.availableProcessors()`, which rounds up to 1 on this app's
  cgroup-limited pods, serializing *every* queue's messages regardless of module. Boot's documented
  `ConnectionFactoryCustomizer` hook looks like the fix but has **no effect**: Spring's own
  `AbstractConnectionFactory.executorService` always overrides it when opening the connection. The actual
  fix — `QueueConfig.rabbitConnectionFactoryExecutorPostProcessor`, a `BeanPostProcessor` calling
  `AbstractConnectionFactory.setExecutor` directly — is validated with the k6 load test (see
  `../loadtest/README.md`): `rendering_queue_consumers_active` summed across queues, capped at 1 before the
  fix, reaches the sum of each queue's configured `concurrency` after it.

## Registration cache
`RegistrationCacheConfig` (`edusharingRepo/cache/`) enables `@EnableCaching` with a bounded, expiring Caffeine
`CacheManager` (`app.registration-cache.*`) for `registrations`, `repositoryKeys` and `privateKey`. It is
**pod-local**: `RepositoryRegistrationStorageService.storeRegistration/removeRegistration` publish a
`RegistrationChangedMessage` on the fanout exchange `app.queue.registrationBroadcastExchange`, and
`RegistrationCacheReceiver` (every role, anonymous queue) evicts the entry on all *other* pods (own `origin` is
skipped). The TTL only covers a missed broadcast. Read-modify-write paths must use
`getRegistrationByRepoIdFresh` (never mutate the shared cached instance and save it back). A missing registration
is deliberately not cached. Keep `RegistrationCacheTest` and `RegistrationCacheBroadcastIntegrationTest` green.

## Session / Redis serialization
`SessionConfig` stores Spring Sessions in Redis using a Jackson 3 (`tools.jackson.*`)
`GenericJacksonJsonRedisSerializer` with Kotlin + Spring Security modules and unsafe default
typing enabled — this is what makes `SecurityContext`, `Duration`, `Long`, etc. round-trip.
Node permissions are cached via `NodeSessionContextRepository`. If you touch session
serialization, keep `SessionConfigTest` green (it asserts the Kotlin/Security round-trip).

Each request works on its own copy of the session and writes back only the attributes it set or
removed, when its response is committed; requests of one browser session run in parallel (a page
with several objects). So `NodePermissionSessionContextRepository` and `NodeSessionContextRepository`
keep **one attribute per node** (`nodePermission:<nodeId>`, `node:<nodeId>`) and write only what
changed: a shared list attribute, rewritten by every request, let a request erase a permission a
parallel render call had just saved (403 for that node's assets). `ConcurrentSessionRequestsTest`
replays such interleavings through the real serializer; keep it green. A final class stored as an
attribute of its own needs its type in the JSON (`@JsonTypeInfo` on `NodePermission`): default
typing only adds `@class` to non-final classes.

## Kotlin / Jackson specifics
- `-Xjsr305=strict` + JSpecify: nullability is enforced against Spring's annotated APIs.
- The kotlin-allopen plugin opens `@Document` classes (MongoDB needs a no-arg/open class).
- Jackson 3 mappers are immutable — build via `JsonMapper.builder()`; never mutate a mapper.

## Testing
- **Integration**: extend `AbstractIntegrationTest` — Testcontainers 2.0 spins up Mongo,
  Redis, RabbitMQ, and MinIO and registers their endpoints via `@DynamicPropertyRegistry`.
  **Requires a running Docker daemon.**
- **Admin OpenAPI contract**: `AdminOpenApiContractTest` boots the context, fetches the
  `administration` group spec, normalizes volatile fields (`servers`, `info.version`) and
  compares to the committed `admin-frontend/src/main/frontend/openapi/admin-api.json`. Run with
  `-Dopenapi.spec.update=true` to (re)write that file. (The springdoc group config lives in
  `src/main/resources/application.properties`; the test mirrors it in the test
  `application.properties` since the latter shadows main on the test classpath.)
- **Slices**: `@WebMvcTest` controllers exclude `SecurityAutoConfiguration` and use `MockMvc`.
- **Mocking**: `@MockkBean` (springmockk) for Kotlin beans; OkHttp `mockwebserver` for
  outbound HTTP; `spring-rabbit-test` for AMQP.

```bash
./service/mvnw -Pdev -pl service clean compile          # fast feedback
./service/mvnw -Pdev -pl service -am clean verify        # full build + tests
./service/mvnw -Pdev -pl service test -Dtest=ModuleRegistryTest
```
