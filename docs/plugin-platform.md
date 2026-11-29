# Plugin Platform Architecture

English | [简体中文](plugin-platform_zh.md)

This document follows the full lifecycle — build → install → start → request → disable/uninstall — and covers modules, key files, component relationships and call chains.

## 1. Design goals

- The gateway core owns platform capabilities: users, RBAC, audit, AccessKey, billing, rate limits, settings and plugin management.
- Every API is contributed by a plugin.
- A plugin can see only **JDK + Kotlin stdlib + `gateway-api`**; Spring, Jackson, MyBatis, Hikari, JDBC drivers and Flyway are the plugin's own modules.
- Plugin dependencies are locked at build time; the runtime consumes the lock without resolving versions.
- Plugins reach the platform only through `GatewayContext`; the Spring container is not exposed.
- A plugin jar is Ed25519-signed, and the signer must be enabled in the trust key table.

## 2. Module map

```mermaid
flowchart LR
    GA[gateway-api<br/>public contract]
    PR[plugin-runtime<br/>class loading / module store / routing / loader]
    PS[plugin-signing<br/>Ed25519]
    PG[plugin-gradle-plugin<br/>plugin build tooling]
    APP[gateway application<br/>platform + plugin management]
    PJ[plugin jar]

    GA --> PR
    GA --> PG
    PS --> PG
    PR --> APP
    PG -->|build, sign, upload| PJ
    PJ -->|install| APP
```

| Module | Responsibility |
|---|---|
| `gateway-api/` | The only dependency a plugin needs: lifecycle, routes, request/response and capabilities |
| `plugin-runtime/` | Gateway-side runtime: platform loader, module loaders, module store, lock, route table, plugin loader |
| `plugin-signing/` | Ed25519 signing and verification shared by the gateway and Gradle tooling |
| `plugin-gradle-plugin/` | Plugin author tooling: descriptor, lock, ABI check, signing, deploy |
| Gateway application `src/main/kotlin/...` | Platform core, management API, database, auth, billing, audit and plugin install orchestration |

## 3. Contract layer: `gateway-api`

Package: `top.fatweb.apimanagement.api.v1`.

### 3.1 Lifecycle and routing

| File | Content |
|---|---|
| `ApiPlugin.kt` | `onStart(GatewayContext)`, `onConfigChanged(GatewayContext, Set<String>)`, `onStop()`, `onUninstall()`, `onPurge()` |
| `GatewayContext.kt` | The plugin's only entry point, aggregating all capabilities |
| `ApiRoutes.kt` | `register(RouteDefinition, ApiHandler)`, valid during `onStart` only |
| `ApiHandler.kt` | Single-request SAM interface |
| `RouteDefinition.kt` | HTTP method, plugin-relative path, route API version, `OperationMetadata` |
| `OperationMetadata.kt` | `operationId`, summary, description, parameters, request body schema, responses, tags |
| `ParameterSpec.kt` / `ParameterLocation.kt` | Parameter name, location (path/query/header/cookie), type, format, enum, required flag, description, example |
| `ResponseSpec.kt` | Response description, response body schema, example, media type |
| `SchemaSpec.kt` | Recursive JSON Schema node for request and response bodies: type, format, properties, required, items, enum, example, nullable |

Routes are exposed as:

```
/api/{pluginId}/v{route.apiVersion}{route.path}
```

A request may use a higher version than the route declares. When multiple declared versions match the same path, the highest declared version not above the requested version wins.

### 3.2 Request and response

| File | Content |
|---|---|
| `ApiRequest.kt` | method, path, requested API version, path/query/header, principal, traceId, interfaceInfo, raw body |
| `ApiResponse.kt` | Business envelope `{code, success, msg, data}`; `raw()` bypasses it for bytes/text |
| `ApiException.kt` | Plugin business exception, converted to the unified error response |
| `ApiPrincipal.kt` / `PrincipalType.kt` | Caller identity: anonymous, logged-in user, AccessKey |
| `InterfaceInfo.kt` | Runtime governance snapshot of the matched interface: code, price, billing mode, rate limit, access mode |
| `Balance.kt`, `UserInfo.kt`, `PluginMetadata.kt` | Read-only platform data and runtime metadata |

### 3.3 Capabilities

| File | Capability |
|---|---|
| `Settings.kt` | Read plugin settings and secrets, write or delete plugin-owned keys |
| `DataSources.kt` | Plugin-private datasources as `javax.sql.DataSource` |
| `Storage.kt` | Content-addressed (SHA-256) storage, location-addressed files, login-free external links |
| `Users.kt` | Read-only user information and balance |
| `AuditSink.kt` / `AuditEvent.kt` | Write platform audit events |
| `EventBus.kt` / `Subscription.kt` | In-process event bus, subscriptions cancelled on unload |
| `HttpCapability.kt` | Outbound HTTP |
| `Scheduler.kt` | Fixed-delay and cron scheduling, cancelled on unload |
| `JsonCodec.kt` | Gateway JSON codec, keeping Jackson types out of the plugin boundary |
| `PluginLogger.kt` | Logger carrying pluginId and traceId |

### 3.4 ABI manifest

The `GenerateGatewayApiAbi` task in `gateway-api/build.gradle.kts` scans compiled classes and writes:

```
META-INF/gateway-api.abi.json
```

It contains JVM descriptors for public/protected classes, constructors, methods and fields. Plugin builds compare plugin bytecode against it.

### 3.5 Java plugin authors

- Callback interfaces are SAMs: `ApiHandler`, `EventBus.EventSubscriber`, `Subscription`.
- Factory methods use `@JvmStatic`; constructors with defaults use `@JvmOverloads`.
- `GatewayContext` exposes accessors such as `ctx.api()` and `ctx.settings()` rather than Kotlin properties.
- `JsonCodec` decodes typed values: Kotlin plugins use `decode<T>(json)`, Java plugins pass `Class` tokens to `decode`, `decodeList`, `decodeMap`.

## 4. Build time: `plugin-gradle-plugin`

```mermaid
sequenceDiagram
    participant Dev as Plugin author
    participant G as Gradle plugin
    participant GW as Running gateway

    Dev->>G: ./gradlew build
    G->>G: compileKotlin
    G->>G: GeneratePluginDescriptor
    G->>G: GeneratePluginLock (GAV + sha256 + edges + groups)
    G->>G: CheckPluginAbi (against gateway-api.abi.json)
    G->>G: genPluginKeys / PreparePluginPubKey
    G->>G: SignPlugin (Ed25519)
    G->>G: verifyPlugin

    Dev->>G: ./gradlew deployPlugin
    G->>GW: POST /system/api/plugin/module/install (per module)
    G->>GW: POST /system/api/plugin/install (plugin jar)
    Note over GW: Missing lock modules are downloaded from app.plugin.module.repositories
```

| File | Responsibility |
|---|---|
| `ApiPluginExtension.kt` | `apiPlugin { }` DSL: pluginId, versionCode, mainClass, requiresGateway, requiresGatewayApi, `sharedLoader`, deploy settings |
| `ApiPlugin.kt` | Applies the plugin, adds `compileOnly gateway-api`, registers tasks, puts generated files into the jar |
| `GeneratePluginDescriptor.kt`, `GenPluginKeys.kt`, `PreparePluginPubKey.kt`, `SignPlugin.kt`, `VerifyPlugin.kt`, `DeployPlugin.kt` | Descriptor, key, signing, verification and deploy tasks |
| `GeneratePluginLock.kt` | Builds `META-INF/api-plugin-deps.json` from `runtimeClasspath` (including shared-loader groups), copies module jars into `build/generated/api-plugin-modules/` as `<group>-<artifact>-<version>.jar` |
| `CheckPluginAbi.kt` | Parses plugin class constant pools and checks class/method/field/constructor references to `top.fatweb.apimanagement.api.*` |
| `plugin-signing/PluginSigner.kt` | Builds the jar manifest, signs, verifies, computes SPKI fingerprints |

### Plugin jar entries

```
META-INF/api-plugin.json        descriptor format 1
META-INF/api-plugin-deps.json   dependency lock
META-INF/plugin.pub.pem         signer public key
META-INF/plugin.sig             Ed25519 signature
```

`GeneratePluginLock` excludes:

- `top.fatweb:api-management-gateway-api` (platform)
- `org.jetbrains.kotlin:kotlin-stdlib*` (platform)
- `org.jetbrains:annotations`

All other runtime dependencies enter the lock and are uploaded as independent modules.

`apiPlugin { sharedLoader("group:artifact", ...) }` writes an optional `groups` field into the
lock: a list of module-digest lists that must be loaded by one class loader. Grouping does not
change packaging or uploads; every member is still an independent module row and jar. It exists
for libraries that assume a flat classpath, such as Flyway's static database-type registry or
MyBatis-Plus's references to POM dependencies marked optional. The DSL takes `group:artifact`
values without versions; the resolved version comes from the classpath.

## 5. Runtime: class loading and module store

### 5.1 Three class loader layers

```mermaid
flowchart TD
    P[PluginClassLoader<br/>plugin jar]
    M1[ModuleClassLoader<br/>loader unit A]
    M2[ModuleClassLoader<br/>loader unit B]
    GA[GatewayApiClassLoader<br/>platform allowlist]
    JDK[JDK / Kotlin stdlib]

    P -->|own classes| P
    P -->|dependency| M1
    P -->|dependency| M2
    M1 -->|direct dependency| M2
    M1 --> GA
    M2 --> GA
    P --> GA
    GA --> JDK
```

| File | Responsibility |
|---|---|
| `classloader/GatewayApiClassLoader.kt` | Allows only `java.`, `javax.`, `jdk.`, `sun.`, `kotlin.`, `org.ietf.jgss.`, `org.w3c.dom.`, `org.xml.sax.`, `top.fatweb.apimanagement.api.`; everything else throws `ClassNotFoundException` |
| `classloader/ModuleClassLoader.kt` | Child-first over one loader unit (one module, or a shared-loader group), then its dependency-unit loaders, then the platform |
| `classloader/PluginClassLoader.kt` | Child-first: plugin jar → lock unit loaders → platform |
| `classloader/ModuleKey.kt` | Sharing key: member set (GAV + sha256) + external dependency-unit fingerprints |
| `classloader/PluginModuleRegistry.kt` | Loader units, global sharing, reference counting, topological loading, `PluginModuleGraph` |

### 5.2 Module store

| File | Responsibility |
|---|---|
| `module/PluginModuleLock.kt` | Lock model and validation: duplicate coordinates, invalid digest, missing dependency, cycle, SNAPSHOT, shared-loader group structure and group-level cycles |
| `module/PluginModuleLockParser.kt` | Parses `META-INF/api-plugin-deps.json`, including `groups` |
| `module/LoaderUnit.kt` | Collapses modules and groups into loader units, orders them dependency-first, rejects unit cycles |
| `module/PluginModuleStore.kt` | Module store interface |
| `module/FileSystemPluginModuleStore.kt` | `data/plugin-modules/<sha256>.jar`; SHA verification, atomic write, size/count limits, GC |

Sharing rules:

- A loader unit is one module, or one declared shared-loader group. The same unit (member set and
  digests) with the same external dependency-unit fingerprints shares one `ModuleClassLoader`.
- Group members see each other without a declared dependency edge. If two members contain the same
  class, the jar that sorts first by digest wins; do not group alternative implementations.
- Grouping must not create a cycle between loader units (`A -> B -> C` with a group `{A, C}` is
  rejected). Groups do not change module rows, references, fetch or GC.
- Different versions have different GAVs and coexist.
- Unloading a plugin releases its unit references; the loader closes when the count reaches zero.
- Disk modules are GC'd against the set of plugin references; unreferenced modules remain until the grace period expires.

## 6. Spring wiring in the gateway

| Bean / component | File | Responsibility |
|---|---|---|
| `GatewayApiClassLoader`, `PluginRouteRegistry`, `PluginModuleRegistry`, `PluginRuntimeLoader` | `config/PluginRuntimeConfig.kt` | Runtime foundation beans |
| `PluginApiHandlerMapping`, `PluginApiHandlerAdapter` | `config/PluginWebConfig.kt` | Connect plugin routes to Spring MVC |
| `PluginPlatformServiceImpl` | `service/api/impl/PluginPlatformServiceImpl.kt` | Install/upgrade/enable/disable/uninstall/reload, settings, interface governance |
| `PluginModuleServiceImpl` | `service/api/impl/PluginModuleServiceImpl.kt` | Module install, reference, release, paging, GC |
| `PluginModuleFetchServiceImpl` | `service/api/impl/PluginModuleFetchServiceImpl.kt` | Fetches missing modules from Maven and tracks per-module progress |
| `PluginModuleDownloader` | `component/plugin/PluginModuleDownloader.kt` | Downloads one module from the configured repositories and verifies digest and size |
| `PluginModuleRefServiceImpl` | `service/api/impl/` | Module references as a MyBatis-Plus service |
| `ApiInterfaceServiceImpl` | `service/api/impl/ApiInterfaceServiceImpl.kt` | Interface row persistence |
| `PluginCapabilityFactory` | `component/plugin/runtime/PluginCapabilityFactory.kt` | Assembles `GatewayContext` capabilities for a plugin |
| `PluginEventBus` | `component/plugin/runtime/PluginEventBus.kt` | In-process events owned by pluginId |
| `PluginScheduler` | `component/plugin/runtime/PluginScheduler.kt` | Fixed-delay/cron tasks cancelled by pluginId |
| `PluginHttpClient` | `component/plugin/runtime/PluginHttpClient.kt` | JDK HttpClient |
| `PluginOpenApiBuilder` | `component/plugin/runtime/PluginOpenApiBuilder.kt` | Builds OpenAPI 3.1 fragments from route metadata |
| `PluginRegistryCache` | `component/plugin/PluginRegistryCache.kt` | Plugin/interface snapshot for the request hot path |
| `PluginConfigSchemaCache` | `component/plugin/PluginConfigSchemaCache.kt` | Config schema cache for installed plugins |
| `PluginInFlightTracker` | `component/plugin/PluginInFlightTracker.kt` | In-flight request counting and drain |

Management entry points:

| Controller | Responsibility |
|---|---|
| `controller/system/ApiPluginController.kt` | Plugin list, detail, install, upgrade, enable/disable, uninstall, reload, config, interface governance |
| `controller/system/PluginModuleController.kt` | Module paging with referencing plugins, upload staging, Maven fetch tasks, delete, GC |
| `controller/system/ApiTrustKeyController.kt` | Trusted signing key management |

## 7. Install / upgrade flow

```mermaid
sequenceDiagram
    participant C as ApiPluginController
    participant S as PluginPlatformServiceImpl
    participant T as TrustKeyService
    participant M as PluginModuleService
    participant R as PluginRuntimeLoader
    participant MR as PluginModuleRegistry
    participant PL as PluginClassLoader
    participant DB as DB / Cache
    participant RR as PluginRouteRegistry

    C->>S: install(jarBytes, jarName)
    S->>S: write data/plugins/<sha256>.jar
    S->>S: verifySignature (PluginSigner + trust store)
    S->>S: read descriptor / lock / plugin-config
    S->>M: installForPlugin(pluginId, lock)
    M->>M: store.install + module/edge/ref rows
    S->>R: load(jar, services)
    R->>MR: acquire(lock)
    MR->>MR: loader units / topological order / shared loaders / refcounts
    MR->>PL: create PluginClassLoader
    R->>PL: loadClass(mainClass)
    R->>R: create RouteCollector + GatewayContextImpl
    R->>PL: onStart(context)
    R->>R: collector.freeze()
    S->>DB: upsert plugin / interface / permission
    S->>DB: write OpenAPI fragment
    S->>RR: replace(pluginId, routes)
    S->>DB: refreshCache
```

### 7.1 Steps

1. `PluginPlatformServiceImpl.install`
   - Check jar size.
   - Compute SHA-256 and write `data/plugins/<sha>.jar`.
   - `verifySignature`:
     - `PluginSigner.readPublicKey`
     - `PluginSigner.verify`
     - `PluginSigner.spkiFingerprint`
     - `IApiPluginTrustKeyService.getByKeyId`, which must return `enable == 1`
   - `readDescriptor`: `PluginDescriptorParser` validates format 1, pluginId, versions, mainClass and version ranges.
   - Read the lock with `PluginModuleLockParser`.
   - Read `META-INF/plugin-config.json`, parse with `PluginConfigSchemaUtil` and publish to `PluginConfigSchemaCache`.
2. Install modules:
   - Missing modules are fetched before the transaction opens: `PluginModuleFetchService.ensure` downloads every module the lock names but the store lacks from `app.plugin.module.repositories`, in order, when `app.plugin.module.online` is true. A response is accepted only when its SHA-256 and size match the lock; the repository that served it is written to the module row's `source` column. With online mode off the install fails and lists the missing coordinates.
   - The console starts the same download through `POST /system/api/plugin/module/fetch` and polls `GET /system/api/plugin/module/fetch/{taskId}`, which reports one step per module with its byte progress. The install endpoint itself also fetches, so a direct API call works without the console.
   - A module enters the store through `PluginModuleController.install` → `IPluginModuleService.stage`: the file is stored, its coordinate is read from `META-INF/maven/**/pom.properties`, and a module row is inserted, so the list answers whether a SHA / GAV is already present. Jars without that metadata (OSGi bundles such as BouncyCastle) stay coordinate-less and show only their SHA and size.
   - `installForPlugin` processes every module in the lock:
     - Find and verify the module in the module store by SHA; a missing or corrupted one fails with `Missing dependency module` / `is corrupted`.
     - Upsert the `PluginModule` row: the lock is authoritative (it fills a missing coordinate and replaces one the jar declares differently, since the lock is covered by the plugin signature), and the plugin reference is written.
     - Write plugin references to `t_b_plugin_module_ref`.
   - The list returns `referenced` and `referencedBy`, and filters by `referenced` and a SHA-256 prefix.
   - Modules no plugin references, including uploads that never got installed, are collected by GC after the grace period.
3. On upgrade, take the current runtime down after the new artifact, lock and config schema are accepted:
   - `runtimeRegistry.unload(..., uninstalling = true)`: drain, unregister routes, cancel events/schedules, `onStop`, `onUninstall`, close loaders.
4. Assemble the runtime:
   - `PluginRuntimeLoader.load`
     - `PluginDescriptorParser.parse`
     - `checkRequirements`: `Semver` + `VersionRange` for `requiresGateway` / `requiresGatewayApi`
     - `PluginModuleRegistry.acquire(lock)`: build the module loader graph
     - `PluginClassLoader`
     - `RouteCollector` + `GatewayContextImpl`
     - Instantiate `mainClass` reflectively
     - Run `onStart` under the plugin TCCL
     - `RouteCollector.freeze()` validates operationId/path conflicts
5. Persist:
   - `upsertPluginRow`: plugin row, descriptor fields, load status, OpenAPI.
   - `endpointRegistrar.register`:
     - Ensure menu/scope/operation/power
     - Build interface codes from `operationId`
     - Update/insert `t_b_api_interface`
     - On path changes, park the row at `#moving:<id>` first to avoid unique-key conflicts
     - Remove interfaces the new version does not provide
   - `routeRegistry.replace(pluginId, loaded.routes)`
   - `refreshCache`: refresh `PluginRegistryCache` and `PluginConfigSchemaCache`
6. Failure cleanup:
   - Close created loaders/runtime
   - Delete the new jar
   - Throw `PluginInstallException`

### 7.2 Upgrade semantics

- A smaller `versionCode` is refused.
- Re-installing the same version is allowed for the development loop.
- Upgrade preserves administrator settings: plugin/interface price, rate limit, access mode, enable flag and permissions, keyed by interface code.
- The replaced version runs `onUninstall`; it does not run `onPurge`.
- The replaced jar file is deleted after the new install succeeds.

## 8. Startup recovery

```mermaid
flowchart TD
    A[Spring startup] --> B[PluginPlatformServiceImpl.run]
    B --> C[loadInstalled]
    C --> D{enabled?}
    D -- no --> E[loadStatus=DISABLED]
    D -- yes --> F[runtimeRegistry.load]
    F --> G[PluginRuntimeLoader.load]
    G --> H{success?}
    H -- yes --> I[routeRegistry.replace + loadStatus=LOADED]
    H -- no --> J[loadStatus=LOAD_ERROR / STARTUP_ERROR]
    I --> K[refreshCache]
    J --> K
```

Related files:

- `PluginPlatformServiceImpl.kt`: `run` / `loadInstalled` / `runtimeRegistry.load` / `refreshCache`
- `PluginRuntimeLoader.kt`: actual loading and `onStart`
- `PluginRouteRegistry.kt`: route recovery
- `PluginRegistryCache.kt`: request hot-path cache

A load failure does not block the gateway. The plugin row is kept, and the management UI shows `loadError` / `loadErrorCode`.

## 9. Request path

```mermaid
sequenceDiagram
    participant Client
    participant MVC as DispatcherServlet
    participant HM as PluginApiHandlerMapping
    participant AI as ApiAccessInterceptor
    participant AD as PluginApiHandlerAdapter
    participant H as ApiHandler

    Client->>MVC: GET /api/echo/v1/ping
    MVC->>HM: getHandler
    HM->>HM: PluginRouteRegistry.match
    HM-->>MVC: PluginInvocation
    MVC->>AI: preHandle
    AI->>AI: resolve interface/plugin, check enabled
    AI->>AI: AccessKey/user/anonymous admission
    AI->>AI: permissions, sliding-window limits, quota, billing precheck
    AI->>AI: in-flight tryEnter + TCCL
    MVC->>AD: handle
    AD->>AD: build ApiRequest
    AD->>H: handle(request)
    H-->>AD: ApiResponse
    AD-->>Client: business envelope / raw
    MVC->>AI: afterCompletion
    AI->>AI: restore TCCL, exit, usage, billing, metrics
```

### 9.1 Route matching

`plugin-runtime/route/PluginRouteRegistry.kt`:

- Regex: `^/api/([^/]+)/v(\d+)(/.*)?$`
- Filter by method + pluginId.
- `PathPattern.matchAndExtract` extracts path variables.
- Request version >= declared version.
- Version first, then pattern specificity (`PathPattern.SPECIFICITY_COMPARATOR`).

`plugin-runtime/route/PluginApiHandlerMapping.kt`:

- Extends `AbstractHandlerMapping`.
- `order = Ordered.HIGHEST_PRECEDENCE + 10`.
- Returns `PluginInvocation` (pluginId, apiCode, version, handler, classLoader).
- Interceptors come from `PluginWebConfig`: `SysLogInterceptor`, `ApiAccessInterceptor`.

### 9.2 Admission and governance

`aspectj/ApiAccessInterceptor.kt`:

- For a non-`PluginInvocation` request, if the URL belongs to an installed but disabled plugin, throw `ApiDisabledException`.
- For `PluginInvocation`:
  - Resolve `ApiInterface` and `ApiPlugin` from `PluginRegistryCache`.
  - Check enabled state.
  - `ApiKeyPrincipal`: permission code; per-user total, per-key and per-API total sliding-window limits; per-user quota and optional per-key quota; billing precheck and balance deduction.
  - `LoginUser`: RESTRICTED permission check; per-user total and per-API total limits; per-user quota; billing precheck; super admin is free.
  - Anonymous: reject when `needKey == 1`; otherwise per-IP and per-API total limits, no quota.
  - Rate limit rejections answer 429 with `Retry-After` and `X-RateLimit-*`; quota rejections keep the business envelope.
  - `PluginInFlightTracker.tryEnter`.
  - Set TCCL to the plugin loader.
- `afterCompletion`:
  - Restore TCCL
  - Exit in-flight
  - Record usage
  - Deduct/charge according to billing mode
  - Write Redis metrics

### 9.3 Request/response adaptation

`plugin-runtime/route/PluginApiHandlerAdapter.kt`:

- Builds `ApiRequest`: path/query/header, principal, traceId, interfaceInfo, raw body.
- Sets TCCL.
- Calls `ApiHandler.handle`.
- `ApiException` → `ApiResponse.fail`.
- Other exceptions/`LinkageError` → 500.
- Serializes normal responses as `{code, success, msg, data}`; `raw` writes bytes directly.
- Restores TCCL.

## 10. Lifecycle states

```mermaid
stateDiagram-v2
    [*] --> LOADED: install + onStart
    LOADED --> DISABLED: setEnabled(false) / runtimeRegistry.unload
    DISABLED --> LOADED: setEnabled(true) / runtimeRegistry.load
    LOADED --> LOADED: reload / upgrade
    LOADED --> LOAD_ERROR: reload / startup failure
    LOAD_ERROR --> LOADED: reload success
    LOADED --> [*]: uninstall (onStop/onUninstall/close)
    DISABLED --> [*]: uninstall
```

### 10.1 Disable

`PluginPlatformServiceImpl.setEnabled(false)`:

- `runtimeRegistry.unload(..., purge=false, uninstalling=false)`
  - `inFlightTracker.beginDrain`
  - `routeRegistry.unregisterPlugin`
  - `eventBus.removePlugin`
  - `scheduler.removePlugin`
  - `inFlightTracker.awaitDrain(10s)`
  - `LoadedPlugin.stop`
  - Does not run `onUninstall`
  - Closes the plugin loader and module graph
- Clears `t_b_api_plugin.openapi`.
- Module references are kept, so enabling again does not require a re-upload.

### 10.2 Enable

`setEnabled(true)`:

- `runtimeRegistry.load(row)` when no runtime exists.
- `runtimeLoader.load`, then `routeRegistry.replace`.
- Regenerates `t_b_api_plugin.openapi` from the mounted routes.
- Sets `loadStatus=LOADED`.

### 10.3 Reload

`reload(pluginId)`:

- Unload the current runtime without `onUninstall`.
- Load from the stored jar.
- Regenerate OpenAPI.
- On failure, write `LOAD_ERROR`.

### 10.4 Uninstall

`uninstall(pluginId, purgeData)`:

1. `runtimeRegistry.unload(purge=..., uninstalling=true)`:
   - drain → unregister routes → cancel events/schedules → `onPurge` (optional) → `onStop` → `onUninstall` → close loaders
2. Release module references
3. Delete interface rows, permission tree and the plugin row
4. Clear the schema cache
5. When `purgeData=true`, delete settings, the SQLite data directory and the plugin file area
6. Delete the jar file
7. `refreshCache`

## 11. `GatewayContext` capability implementations

`component/plugin/runtime/PluginCapabilityFactory.kt` builds `PluginRuntimeServices` for each plugin, and `GatewayContextImpl` exposes them.

| Capability | Implementation |
|---|---|
| `api()` | `RouteCollector` (during startup) → `RegisteredRoute` |
| `settings()` | `PluginSettingReader` + `IApiPluginSettingService` + `PluginConfigSchemaCache` |
| `dataSources()` | `PluginDatasourceFactory` (Hikari pool / SQLite file from the schema) |
| `storage()` | `PluginStorageFactory` → `PluginStorageImpl` (implements `gateway-api` `Storage`) |
| `users()` | `UserMapper` + `UserInfoMapper` + `IApiAccountService` |
| `audit()` | `EventLogMapper` |
| `events()` | `PluginEventBus.scoped(pluginId)` |
| `http()` | `PluginHttpClient.capability()` |
| `scheduler()` | `PluginScheduler.scoped(pluginId)` |
| `json()` | Gateway `JsonMapper` |
| `logger()` | SLF4J logger named `plugin.<pluginId>` |
| `metadata()` | descriptor + gateway/API versions |

## 12. Data model

```mermaid
erDiagram
    t_b_api_plugin ||--o{ t_b_api_interface : owns
    t_b_api_plugin ||--o{ t_b_api_plugin_setting : has
    t_b_api_plugin_trust_key ||--o{ t_b_api_plugin : signs
    t_b_plugin_module ||--o{ t_b_plugin_module_ref : referenced_by
    t_s_menu ||--o{ t_s_scope : contains
    t_s_scope ||--o{ t_s_operation : contains
    t_s_operation ||--|| t_s_power : grants
```

| Table | Purpose |
|---|---|
| `t_b_api_plugin` | Plugin row: versions, jar hash, signer, descriptor fields, load status/error, OpenAPI |
| `t_b_api_interface` | Route/interface row: code, path, method, apiVersion, billing/rate limit/access mode |
| `t_b_api_plugin_setting` | Plugin settings (secrets stored encrypted) |
| `t_b_api_plugin_trust_key` | Trusted signing public keys |
| `t_b_plugin_module` | Dependency module: `module_version` is the Maven version, `version` is the optimistic lock; the coordinate stays empty until a plugin claims a jar without Maven metadata |
| `t_b_plugin_module_ref` | Plugin-to-module reference with `version` optimistic lock |
| `t_s_menu` / `t_s_scope` / `t_s_operation` / `t_s_power` | Permission tree for plugin interfaces |

Entities:

- `entity/api/ApiPlugin.kt`
- `entity/api/ApiInterface.kt`
- `entity/api/PluginModule.kt`
- `entity/api/PluginModuleRef.kt`
- `entity/permission/Menu.kt`, `Scope.kt`, `Operation.kt`, `Power.kt`

`PluginPlatformServiceImpl` and `PluginModuleServiceImpl` follow MyBatis-Plus conventions:

- Interfaces extend `IService<Entity>`
- Implementations extend `ServiceImpl<Mapper, Entity>`
- Main entities use `save` / `updateById` / `getOne` / `list` / `page` / `removeById`

## 13. Settings, datasources, storage, OpenAPI

### 13.1 Settings

- Plugin jar contains `META-INF/plugin-config.json`.
- Install parses it with `PluginConfigSchemaUtil` and publishes it to `PluginConfigSchemaCache`.
- `GatewayContext.settings().get/getSecret/save/remove/all` delegate to `PluginSettingReader` / `IApiPluginSettingService`.
- `all()` returns stored plugin-owned keys plus declared non-secret values (stored or default); secrets never appear.
- Keys declared by the schema are administrator-owned; `save` and `remove` refuse them, and secrets are decrypted by the gateway.
- After a datasource-related setting changes, `updatePluginConfig` calls `reload(pluginId)` after transaction commit.
- Any other committed save that changed a declared value calls `ApiPlugin.onConfigChanged(context, changedKeys)` on the mounted instance. A save that remounts the plugin (datasource key changed, or the plugin was down from a failed mount) is observed through the new instance's `onStart` instead.
- Every administrator config save is recorded as a `PLUGIN_CONFIG_UPDATE` audit event.

### 13.2 Datasources

`component/plugin/PluginDatasourceFactory.kt`:

- Creates datasources from the schema's `datasources` declarations.
- SQLite: gateway supplies `data/db/plugin/{pluginId}/{name}.db`.
- MySQL: builds the JDBC URL from settings and creates a Hikari pool.
- A plugin reaches only its own pools through `context.dataSources()`.

### 13.3 Storage

`component/plugin/PluginStorageImpl.kt`:

- Implements the `gateway-api` `Storage`.
- Content-addressed: `IStorageBlobService`, SHA-256 deduplication + reference counting.
- Location-addressed: `FileStorageProvider`, confined to `plugin-data/{pluginId}/...`.
- External links: local HMAC-signed URLs or S3 presigned URLs.

### 13.4 OpenAPI

`component/plugin/runtime/PluginOpenApiBuilder.kt`:

- Builds OpenAPI 3.1 JSON from `RegisteredRoute` + `OperationMetadata`.
- Parameters carry `type`, `format`, `enum`, `required`, `description` and `example`.
- Responses carry `description`, a schema and `example` under the declared `mediaType` (`application/json` by default); an operation without responses falls back to `200 OK`.
- Request and response body schemas are declared with `SchemaSpec` and rendered to JSON Schema, so plugins never hand-write schema JSON.
- Writes it to `t_b_api_plugin.openapi`.
- `ApiDocServiceImpl` reads that field to serve the user-facing API docs page, restricted by `ApiDocConverter.restrictedTo` to the interfaces the caller may call: an operation the caller cannot call is dropped from the served paths, and a path left empty is removed.

## 14. Versions, ABI, signing, security

### Versions

- `requiresGateway`: gateway application version range.
- `requiresGatewayApi`: gateway-api contract version range; its minimum version is also the plugin's gateway-api compile dependency.
- `apiVersion`: derived from the major version of the `requiresGatewayApi` minimum.
- The gateway-side gateway-api version and major come from `META-INF/gateway-api.properties` in the gateway-api jar.
- `RouteDefinition.apiVersion`: the plugin's own HTTP API version (the `v{n}` in the URL), unrelated to the contract versions.
- `Semver` / `VersionRange` are checked in `PluginRuntimeLoader.checkRequirements`; a local `1.0.0-SNAPSHOT` has its qualifier stripped before comparison.

### ABI

- `gateway-api` builds `META-INF/gateway-api.abi.json`.
- `CheckPluginAbi` scans plugin bytecode at build time and fails on a missing class/method/field/constructor.
- The runtime checks the API major and version ranges; full symbol verification is a build-time check.

### Signing

- `PluginSigner`: builds a SHA-256 manifest of all non-signature entries, appends the public key PEM, then signs with Ed25519.
- Install verifies the signature and the trust store.
- Modules are outside the plugin signature, but the lock records each module's SHA-256, and the module store verifies it on write/read.

### Security boundary

- This is not a sandbox; signed, trusted plugin code in the same JVM can still use reflection.
- Dependency modules come from an administrator upload, the deploy tool, or the Maven repositories configured on the gateway. A lock only names coordinates, digests, sizes and dependency edges; the gateway never follows a URL from the lock, so a plugin cannot make it request an arbitrary URL. A running plugin cannot trigger an install.
- The gateway exposes only the JDK, Kotlin stdlib and `gateway-api` to a plugin.

## 15. Key call index

| Entry | Main call chain |
|---|---|
| Install plugin | `ApiPluginController.install` → `PluginPlatformServiceImpl.install` → `PluginModuleFetchService.ensure` → `PluginModuleServiceImpl.installForPlugin` → `PluginRuntimeLoader.load` → `PluginModuleRegistry.acquire` → `ApiPlugin.onStart` → `endpointRegistrar.register` → `PluginRouteRegistry.replace` |
| Fetch modules | `PluginModuleController.fetch` → `PluginModuleFetchServiceImpl.start` → `PluginModuleDownloader.download` → `PluginModuleServiceImpl.stage` |
| Upload module | `PluginModuleController.install` → `PluginModuleServiceImpl.stage` → `FileSystemPluginModuleStore.install` + staged module row |
| Startup recovery | `PluginPlatformServiceImpl.run` → `loadInstalled` → `runtimeRegistry.load` → `PluginRuntimeLoader.load` |
| Request | `PluginApiHandlerMapping.getHandlerInternal` → `ApiAccessInterceptor.preHandle` → `PluginApiHandlerAdapter.handle` → `ApiHandler.handle` |
| Disable | `ApiPluginController.updatePluginStatus` → `PluginPlatformServiceImpl.setEnabled(false)` → `runtimeRegistry.unload` |
| Uninstall | `ApiPluginController.uninstall` → `PluginPlatformServiceImpl.uninstall` → `runtimeRegistry.unload` → `remove` rows → `refreshCache` |
| Save settings | `ApiPluginController.updateConfig` → `PluginPlatformServiceImpl.updatePluginConfig` → `onCommitted { reload or runtimeRegistry.notifyConfigChanged }` + `PLUGIN_CONFIG_UPDATE` audit |
| Documentation | `UserApiDocController` → `ApiDocServiceImpl` → the `openapi` field generated by `PluginOpenApiBuilder` |

## 16. Current boundaries

- Online downloads fetch only the exact modules recorded in a plugin lock from `app.plugin.module.repositories`; the gateway never resolves versions and never follows a URL supplied by a plugin.
- Fetched modules are shareable like uploaded ones; the console shows each dependency and its download progress before the plugin is installed.
- Runtime ABI checks cover the API major and version ranges; full symbol verification happens at build time.
- Example plugins are maintained in a separate repository.
