# notification-service 1.6.0

1.6.0 builds on 1.5.0: everything in the [1.5.0 release notes](./RELEASE_NOTES_1.5.0.md) applies.
It makes WhatsApp template bindings listable, and shows them in the template admin API as read-only templates (DD-44).
Nothing changes for applications without `whatsapp-core`, and nothing changes on the send path.

## Highlights

- **Listing WhatsApp bindings.**
  `WhatsAppTemplateRegistry` gains read-only default methods: `tenants()`, `listOwn(tenantId)` for exactly one layer, and `list(tenantId)` for the effective bindings of a tenant (tenant entries over `default`), equal to what `find` returns for each id.
  The YAML registry lists its bindings; the store-backed registry merges the published store bindings over the YAML ones with the same rules as `find`, so a binding that is not approved or does not parse is not listed and hides the YAML binding of its level.
- **WhatsApp in the template admin API.**
  With a template store, `TemplateAdminService` and the REST API under `/admin/templates` list the YAML bindings as built-ins of channel `whatsapp` (`builtIn`, `builtInTenants`), include tenants' own bindings in `tenant-overrides`, and return each binding from `get` as JSON content: `name`, `language`, `header`, `body` and `buttons`, in the shape the store reads.
  Preview returns the JSON and validate accepts it; drafts, publish, restore, discard and reset are refused with `READ_ONLY_CHANNEL` (HTTP 403) while `whatsapp` is not in `notification.template.store.editable-channels`, which is the default.
- **`TemplateCatalog` SPI.**
  A small SPI in `notification-core` through which a channel module contributes read-only templates that are not FreeMarker files; `whatsapp-core` implements it as `WhatsAppTemplateCatalog`.

## Enabling

Nothing to configure.
With `whatsapp-core` on the classpath (every WhatsApp provider brings it) and a template store (`notification.template.store.type: memory | jdbc`), the WhatsApp bindings appear in the admin API.
Declare a `WhatsAppTemplateCatalog` bean to replace the default one.
If you build `TemplateAdminService` yourself, pass `new WhatsAppTemplateCatalog(registry)` in the new `catalogs` component of `TemplateAdminService.Options`, with the registry under the store (`StoreBackedWhatsAppTemplateRegistry.fallback()`), or use `WhatsAppTemplateCatalog.of(registry)`, which unwraps it.

## API additions and compatibility

No type, method or constructor was removed, and no existing behaviour changed for applications without a catalog.

- `WhatsAppTemplateRegistry`: default methods `tenants()`, `listOwn(String)`, `list(String)` and the static `isDefaultTenant(String)`; it stays a `@FunctionalInterface`, and a registry that only implements `find` lists nothing.
- `PropertiesWhatsAppTemplateRegistry`: implements `tenants()` and `listOwn(String)`.
- `StoreBackedWhatsAppTemplateRegistry`: implements the three listing methods and gains `fallback()`.
- New `WhatsAppTemplateCatalog` (with `toJson(WhatsAppTemplateBinding)`) in `whatsapp-core`, auto-configured by `WhatsAppChannelAutoConfiguration`.
- New `TemplateCatalog` in `com.lazydevs.notification.core.template.admin`.
- `TemplateAdminService.Options` gains a `catalogs` component; the existing three- and four-argument constructors remain and pass none.
  Two catalogs for one channel are refused.
- `TemplateAdminService.tenantOverrides` may now contain a summary with neither a published version nor a draft: a tenant's read-only catalog entry, whose content `get` returns.

## Upgrading

- If your admin UI reads `tenantOverrides` (or `GET /admin/templates/tenant-overrides`), handle a row whose `published` and `draft` are both `null`.
- A custom `WhatsAppTemplateRegistry` keeps working; implement `tenants()` and `listOwn(tenantId)` to have its bindings listed.

## Design

- [DD-44: WhatsApp bindings in the template admin](./design-decisions/44-whatsapp-bindings-in-the-template-admin.md)
