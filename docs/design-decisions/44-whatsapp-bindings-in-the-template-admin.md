# Decision 44: WhatsApp bindings in the template admin

## Status: DECIDED

Extends [DD-35](./35-whatsapp-channel-and-meta-provider.md) and [DD-38](./38-template-store-and-admin-api.md).

## Context

A host's admin UI lists templates through `TemplateAdminService` (DD-38).
WhatsApp templates are not FreeMarker files: they are `WhatsAppTemplateBinding`s (approved template name, language, header and body variables in placeholder order, buttons) that `WhatsAppTemplateRegistry.find(tenantId, templateId)` resolves, from `notification.whatsapp.templates.<tenant>.<id>` and, with a template store, from published `json` bindings.
The registry could only look up one id, so nothing could enumerate the bindings, and admin UIs showed an empty WhatsApp tab unless a binding had been published to the store.

Two constraints shape the fix:

- `WhatsAppTemplateRegistry` is a public SPI that hosts implement (for example over a database), so the change must not break an implementation that only has `find`.
- `notification-core` does not depend on `whatsapp-core` (the dependency runs the other way), and hosts without WhatsApp must see no change at all.

## Decision

### Registry listing (`whatsapp-core`)

Three read-only default methods on `WhatsAppTemplateRegistry`:

```java
default Set<String> tenants()                                    // tenants with bindings of their own
default Map<String, WhatsAppTemplateBinding> listOwn(String tenantId)  // exactly one layer, no fallback
default Map<String, WhatsAppTemplateBinding> list(String tenantId)     // effective set for the tenant
static boolean isDefaultTenant(String tenantId)                  // null or "default"
```

- `null` and `default` name the default layer; any other value, blank included, is a tenant, exactly as `find` treats it.
- Maps are keyed by logical template id and sorted by it.
- `list` is defined by `find`: `list(t).get(id)` equals `find(t, id).orElse(null)` for every id.
  Its default overlays `listOwn(t)` on `listOwn(null)`, which is exactly what a plain tenant-then-default `find` does.
- `tenants` may name a tenant whose own bindings turn out empty (for example a store binding that does not parse), but never misses one that has some.
- The defaults list nothing, so a registry that only implements `find` keeps compiling and working, and the interface stays a `@FunctionalInterface`.

`PropertiesWhatsAppTemplateRegistry` implements `tenants` and `listOwn` from its bound map; the inherited `list` already matches its `find`.

`StoreBackedWhatsAppTemplateRegistry` merges the store's published bindings over the fallback's with the rules of `find`:

- `list(t)` collects every id the fallback lists for `t` or the store has published for `t` or the default layer, and keeps what `find(t, id)` returns, so the two cannot disagree, including the subtle cases (a tenant's YAML binding beats a default store binding; with a custom fallback the store's default binding is consulted before the fallback).
- `listOwn(t)` applies the per-level rule: a published store binding of that level replaces the fallback's; one that is not sendable (approval status other than `APPROVED` or untracked) or does not parse removes it, as `find` would.
- `tenants()` is the fallback's tenants plus the store tenants with a sendable published binding, judged through the same cache as `find` and `listOwn`, so the three agree while an approval change is still in flight.
- Store lookups go through the same cache as `find`; the list of ids comes from `TemplateStore.summaries` on every call, which is an admin operation, never the send path.
- A new `fallback()` accessor returns the registry consulted after the store.

### Why this shape

- **Map, not a richer entry type.**
  The listing holds only sendable bindings, so a provider status would always read "approved or untracked" and add nothing.
  The statuses that matter (submitted, rejected, paused) belong to store versions, and the admin listing already shows them there (`defaultOverride.approvalStatus`).
  Keeping `WhatsAppTemplateBinding` as the value means callers need no new type to learn.
- **`listOwn` next to `list`.**
  An editor has to show which layer a binding comes from and keep the default binding visible when a tenant replaces it.
  That cannot be recovered from the effective set alone: a tenant binding identical to the default one would be indistinguishable from inheritance.
- **`tenants` as a separate call** instead of a map of every layer, so a database-backed registry can answer it with one cheap query and list one layer at a time.

### Admin integration: the `TemplateCatalog` SPI (`notification-core`)

```java
public interface TemplateCatalog {
    String channel();                              // "whatsapp"
    Set<String> tenants();                         // tenants with entries of their own
    Map<String, String> templates(String tenantId);  // one layer, content by template id; null = default
}
```

`TemplateAdminService.Options` gains `List<TemplateCatalog> catalogs` (the previous constructors remain and pass none; two catalogs for one channel are refused).
The service treats catalog entries as the channel's built-in baseline, which is what YAML bindings are: deploy-time configuration reviewed in git, with store overrides on top.

| Operation | Catalog entry |
|---|---|
| `list` | `builtIn` for a default-layer entry, the tenant in `builtInTenants` for a tenant entry; `editable` follows `editable-channels` (false for `whatsapp` by default) |
| `tenantOverrides` | a tenant entry without a store entry for the same key is a `TemplateSummary(key, null, null)`; a store entry for the key is listed instead |
| `get` | the entry is the layer's `builtInContent`, effective source `TENANT_BUILT_IN` or `DEFAULT_BUILT_IN`, inherited content for tenants without their own; a store override still wins and the catalog content stays visible as drift |
| `preview`, `validate` | unchanged for `json` channels: the content must be a JSON object, preview returns it pretty-printed, no FreeMarker render |
| `saveDraft`, `publish`, `restore`, `discard`, `reset` | refused with `READ_ONLY_CHANNEL` (HTTP 403) while the channel is not editable, which is the default for `whatsapp` |

A catalog entry takes the place of a built-in `.ftl` file with the same key, as a binding takes the place of the FreeMarker fallback on the send path; a WhatsApp `.ftl` without a binding is still shown as before.
Ids and tenants that cannot be template keys (DD-38's safe segment rule, for example a YAML tenant `acme corp`) are skipped in the admin view; the send path is unaffected.

`whatsapp-core` implements the SPI as `WhatsAppTemplateCatalog`, over the registry's `tenants` and `listOwn`.
`WhatsAppTemplateCatalog.of(registry)` unwraps a `StoreBackedWhatsAppTemplateRegistry` to its fallback, because the admin service reads store bindings from the store itself; showing them through the catalog too would list each one twice.
`WhatsAppChannelAutoConfiguration` declares the catalog bean (`@ConditionalOnMissingBean(WhatsAppTemplateCatalog.class)`), and `NotificationTemplateStoreAutoConfiguration` passes every `TemplateCatalog` bean to the admin service.
No new module dependency is added: `whatsapp-core` already depends on `notification-core`.

### Content shape

A WhatsApp catalog entry is the binding as JSON in the shape the store reads (DD-38), so it can be pasted into a store draft unchanged:

```json
{
  "name" : "order_shipped",
  "language" : "en",
  "header" : [ "customerName" ],
  "body" : [ "customerName", "orderNumber" ],
  "buttons" : [ {
    "index" : 0,
    "subType" : "url",
    "variable" : "trackingToken"
  } ]
}
```

Every field is always present, in this order; `header` and `body` are the `templateData` keys of the placeholders `{{1}}`, `{{2}}`, ... in order, and empty lists are written as `[ ]`.
It is printed with Jackson's default pretty printer, the printer the admin preview uses, so previewing the content returns the same text.
`WhatsAppTemplateCatalog.toJson(binding)` produces it.

### Enabling

Nothing to configure: with `whatsapp-core` on the classpath (it comes with every WhatsApp provider) and a template store (`notification.template.store.type=memory|jdbc`), the admin service and the REST API under `/admin/templates` list the bindings.
Replace the catalog by declaring a `WhatsAppTemplateCatalog` bean; any other channel module can contribute a `TemplateCatalog` bean the same way.
A host that builds `TemplateAdminService` itself passes `new WhatsAppTemplateCatalog(registry)` in `Options`.

## Alternatives considered

- **A `TemplateSource` for WhatsApp.**
  The admin service already lists and reads a `TemplateSource`, but the engine serves every `TemplateSource` document to FreeMarker, so the WhatsApp FreeMarker fallback would render binding JSON as message text.
- **Synthesising store versions for YAML bindings** in `tenantOverrides` and `get`.
  It would invent versions, actors and timestamps that no store holds, and an editor could not tell configuration from an override.
- **Making catalog entries read-only regardless of `editable-channels`.**
  A host that sets `editable-channels: [..., whatsapp]` asked to edit WhatsApp bindings through the store (DD-38); refusing that would take away a working feature.
  The entries themselves are never written, only overridden in the store, as built-in files are.
- **A dependency from `notification-core` on `whatsapp-core`.**
  It would reverse the module graph and pull WhatsApp into every host.

## Consequences

- Admin UIs show WhatsApp bindings from configuration with their layering, read-only by default, through the existing list, get and tenant-override calls and endpoints.
- Hosts without `whatsapp-core` (and so without a `TemplateCatalog` bean) get identical results from every admin call.
- Custom registries show nothing until they implement `tenants` and `listOwn` (or `list` for their own direct use); `find` keeps working unchanged.
- The admin view of an unsendable store binding is unchanged: `get` reports the published override as effective even though a send would fail; its approval status is on the published version.

## Testing

- `PropertiesWhatsAppTemplateRegistryTest`: tenant over default, default fallback, `tenants` without the default or empty tenants, `list` equal to `find`, empty registries and the defaults of a `find`-only registry.
- `StoreBackedWhatsAppTemplateRegistryTest`: store over YAML per level, `list` equal to `find` for every tenant and id, rejected, paused and submitted bindings hiding the YAML of their level, unparseable bindings, tenants from the store, a custom fallback.
- `TemplateAdminServiceCatalogTest`: list, tenant overrides (no duplicates with store entries), get with layering, shadowing and drift, preview and validate, every write refused, an editable WhatsApp channel still taking store overrides, identical results without a catalog, duplicate catalogs refused.
- `WhatsAppTemplateCatalogTest`: the JSON shape and its round trip through the store's reader, the catalog over the registry layers, unwrapping the store-backed registry, and the auto-configured admin service end to end.
- `TemplateAdminControllerTest`: the WhatsApp items over REST (list, tenant overrides, get, preview, a refused draft) and nothing without a catalog.
- `TemplateStoreStarterTest`: no catalog bean and no WhatsApp items in starter mode without WhatsApp.
