# notification-service 1.7.0

1.7.0 builds on 1.6.0: everything in the [1.6.0 release notes](./RELEASE_NOTES_1.6.0.md) applies.
It shows the WhatsApp template Meta approved behind a binding in the template admin preview, with its approval state and a check of the binding's variables, and adds a refresh operation (DD-45).
It is opt-in: nothing changes for applications that do not set a WhatsApp Business Account id, and nothing changes on the send path.

## Highlights

- **Approved wording in the WhatsApp preview.**
  With `whatsapp-provider-meta`, a template store and `waba-id` in a tenant's Meta provider properties, `TemplateAdminService.preview` (and `POST /admin/templates/whatsapp/{templateId}/preview`) returns, next to the binding JSON in `text`, a `WhatsAppTemplatePreview` as `payload`.
  It carries the approval `status` (`APPROVED`, `PENDING`, `REJECTED`, `PAUSED`, `DISABLED`, `UNKNOWN`), `category`, `qualityRating`, `reason` and `fetchedAt`; the header, body and footer raw (with `{{n}}`) and rendered with the sample values, cut into text and variable segments a UI can highlight; the buttons with their URL and the URL with its dynamic suffix filled in; and, per header, body and URL button, the binding's variable count against the template's placeholders with the missing placeholders and unused variables.
- **Refresh.**
  `TemplateAdminService.refresh(key)` and `POST /admin/templates/{channel}/{templateId}/refresh` drop the cached definition, read it again from Meta and return the fresh preview of the layer's content.
  It writes nothing, so it works while WhatsApp is read-only.
- **Seeded sample model.**
  `get` returns the binding's variable keys with empty values as `sampleModel` when nothing else provides one, so an editor sees which values to fill in.
- **Read SPI for template definitions.**
  `WhatsAppTemplateDefinitionSource` in `whatsapp-core`, the read side of the template approval client sketched in DD-38, returns a typed `WhatsAppTemplateLookup` (`FOUND`, `NOT_FOUND`, `UNAVAILABLE`, `NOT_CONNECTED`) and never throws.
  `whatsapp-provider-meta` implements it as `MetaTemplateDefinitionSource` over `GET /{waba-id}/message_templates`: cursor pagination on the configured host only, the requests of a lookup bounded together by the provider `timeout` (body included; connection resolution runs outside it), found and not-found results cached for 10 minutes in a bounded cache, failures not cached, and the access token never logged.

## Enabling

```yaml
notification:
  template:
    legacy-helpers: false
    store:
      type: memory                       # or jdbc
  tenants:
    default:
      channels:
        whatsapp:
          enabled: true                  # the standalone server: WHATSAPP_ENABLED=true
          providers:
            meta:
              properties:
                phone-number-id: ${WHATSAPP_META_PHONE_NUMBER_ID}
                access-token: ${WHATSAPP_META_ACCESS_TOKEN}
                waba-id: ${WHATSAPP_META_WABA_ID}   # turns the preview on
```

- The token needs the `whatsapp_business_management` permission; without it the preview shows `UNAVAILABLE` with Meta's message.
- With a `MetaCredentialsProvider` that returns the WABA id (`MetaCredentials.wabaId`), set `notification.whatsapp.meta.template-definitions.enabled: true` instead; its WABA id wins over the property.
- `notification.whatsapp.meta.template-definitions.cache-ttl` (default `10m`) and `.cache-max-size` (default `1000`) tune the cache; `enabled: false` turns the feature off.
- The standalone server reads the WABA id from `WHATSAPP_META_WABA_ID`; WhatsApp must be on there too (`WHATSAPP_ENABLED=true`), otherwise the preview reports `NOT_CONNECTED`.
- A host that builds `TemplateAdminService` itself passes `WhatsAppTemplateCatalog.of(registry, source)` in `Options`, with a `MetaTemplateDefinitionSource` or its own `WhatsAppTemplateDefinitionSource`.

## API additions and compatibility

No type, method or constructor was removed, and no existing behaviour changed for applications that do not enable the feature.

- `whatsapp-core`: new `WhatsAppTemplateDefinitionSource`, `WhatsAppTemplateLookup`, `WhatsAppTemplateDefinition` and `WhatsAppTemplatePreview` (with `of(binding, lookup, model)`).
  `WhatsAppTemplateCatalog` gains the constructor `(registry, source)`, `of(registry, source)`, `definitions()`, `fromJson(String)` (the store's binding reader, now public) and implements the new `TemplateCatalog` methods.
- `whatsapp-provider-meta`: new `MetaTemplateDefinitionSource`, `MetaTemplateConnection`, `MetaTemplateConnectionResolver`, `PropertiesMetaTemplateConnectionResolver`, `MetaTemplateDefinitionProperties` and the auto-configuration `MetaTemplateDefinitionAutoConfiguration`.
  The `waba-id` property, until now informational, is the account the definitions are read from.
- `notification-core`: `TemplateCatalog` gains the default methods `preview`, `refresh` and `sampleModel`, which add nothing by default; `TemplateAdminService` gains `refresh(TemplateKey)`.
  `preview` may now return a `payload` for a catalog channel; `validate` and `publish` never ask the catalog.
- `notification-rest`: new endpoint `POST /admin/templates/{channel}/{templateId}/refresh` (400 for a channel without a catalog, 404 for a missing template).

## Upgrading

- A custom `MetaHttpTransport` must honour `MetaHttpRequest.method()`: template reads are `GET`, sends stay `POST`.
- If your admin UI reads the WhatsApp preview, `payload` is either `null` (not enabled) or a `WhatsAppTemplatePreview`, identified by `payload.channel == "whatsapp"`.

## Design

- [DD-45: WhatsApp template definitions in the admin preview](./design-decisions/45-whatsapp-template-definitions-in-the-preview.md)
