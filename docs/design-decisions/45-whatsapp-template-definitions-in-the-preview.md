# Decision 45: WhatsApp template definitions in the admin preview

## Status: DECIDED

Extends [DD-35](./35-whatsapp-channel-and-meta-provider.md), [DD-38](./38-template-store-and-admin-api.md) and [DD-44](./44-whatsapp-bindings-in-the-template-admin.md).

## Context

Since 1.6.0 the template admin lists WhatsApp bindings and previews one as its JSON (DD-44).
A binding names an approved template and the `templateData` keys of its placeholders, but it has no wording: the approved text, the buttons and the approval state live at Meta.
An editor therefore cannot see what a recipient will read, whether the template is still approved, or whether the binding fills every placeholder; a binding with six body variables for a template with seven placeholders fails only when a message is sent.

DD-38 sketched a `TemplateApprovalClient` that would submit templates to the provider and sync their status, and did not build it.
This decision builds its read side only.

Constraints:

- `notification-core` must not depend on `whatsapp-core` (DD-44), so the admin service cannot know WhatsApp types.
- Admin operations must never fail because Meta is slow, down, or rejects the token.
- Hosts that do not opt in must see the 1.6.0 behaviour exactly, and nothing changes on the send path.
- The access token must never appear in a log line, an exception message or a response.

## Decision

### Read SPI (`whatsapp-core`)

```java
public interface WhatsAppTemplateDefinitionSource {
    WhatsAppTemplateLookup find(String tenantId, String name, String language);
    default void evict(String tenantId, String name, String language) { }
    default WhatsAppTemplateLookup refresh(String tenantId, String name, String language) { evict(...); return find(...); }
}
```

- `WhatsAppTemplateLookup` is a typed outcome, never an exception: `FOUND` with a `WhatsAppTemplateDefinition`, `NOT_FOUND` (the provider answered and has no such template in that language), `UNAVAILABLE` (no answer, an HTTP error, an unreadable body; with a message), or `NOT_CONNECTED` (no provider account configured for the tenant, nothing asked).
- `WhatsAppTemplateDefinition` holds `name`, `language`, `status` (`APPROVED`, `PENDING`, `REJECTED`, `PAUSED`, `DISABLED`, anything else `UNKNOWN`), `category` (`UTILITY`, `MARKETING`, `AUTHENTICATION`, else `UNKNOWN`), `qualityRating`, `reason`, the `header` (format and text), `body`, `footer`, the `buttons` (`URL`, `QUICK_REPLY`, `PHONE_NUMBER`, `COPY_CODE`, else `OTHER`; text, URL with its dynamic `{{1}}` suffix, phone number) and `fetchedAt`.
- The lookup takes the tenant: the WhatsApp Business Account (WABA) belongs to the tenant's credentials, and tenants may have their own.

**Naming for the submit side.**
The definition type carries the components a template is submitted with, so a later `WhatsAppTemplateSubmitter` (the write half of DD-38's approval client) can take the same `WhatsAppTemplateDefinition`.
In the Meta module the Graph JSON mapping lives in `MetaTemplateJson`, apart from the HTTP calls, so the submit side maps the other way in the same place.
Neither is built now.

### Meta implementation (`whatsapp-provider-meta`)

`MetaTemplateDefinitionSource` calls

```
GET {base-url}/{api-version}/{waba-id}/message_templates?name={name}&fields=name,language,status,category,components,quality_score,rejected_reason
Authorization: Bearer {access-token}
```

- Only documented fields are requested: Graph refuses the whole call when one field is unknown.
- The `name` filter is not an exact match at Meta, so the exact name and the language (case-insensitive) are picked from the answer.
- Pagination follows `paging.cursors.after` while Meta reports a `next` page, at most 20 pages, always on the configured `base-url`: Meta's absolute `next` link is never followed, so the token cannot go to another host.
- The requests of one lookup take at most the provider's `timeout` (default 10s) together, measured on a monotonic clock; each request gets what is left of it, and the whole exchange, response body included, is abandoned (and its thread interrupted) when the budget runs out.
  Resolving the connection, which may call a `MetaCredentialsProvider`, runs before and outside that budget, also on a cache hit; a slow credentials provider delays the preview by its own duration.
- `quality_score.score` becomes `qualityRating`.
  `rejected_reason` is the `reason` unless it is `NONE`; the template object has no field for why a template is paused or disabled, so for those the reason states the status and the quality rating (`Paused by Meta; quality rating RED`).
- An HTTP error becomes `UNAVAILABLE` with the status and Graph's error code and message (`Meta answered HTTP 401 (code 190): Invalid OAuth access token.`); messages are cut to 300 characters and the token is replaced by `(hidden)` should Meta ever echo it.
- Requests go through the module's `MetaHttpTransport`, now with method `GET`; a custom transport must honour the request method.

**Cache.**
`FOUND` and `NOT_FOUND` are cached per base URL, API version, WABA id, name and language (case-insensitive) in a bounded Caffeine cache for `cache-ttl` (default 10 minutes, at most `cache-max-size`, default 1000, entries).
Tenants sharing an account share entries.
`UNAVAILABLE` is not cached, so the next preview asks again.
`evict`, `refresh` and `evictAll` drop entries.
`refresh` asks Meta without reading the cache.
A lookup that started before an eviction never writes its older answer back: evictions are numbered, and a lookup stores its answer only when no eviction of its key (or of all keys) happened since it started.

**Connections.**
`MetaTemplateConnectionResolver` finds the tenant's `MetaTemplateConnection` (base URL, API version, timeout, token, WABA id).
The default, `PropertiesMetaTemplateConnectionResolver`, follows the send path: the tenant's configuration (or the default tenant's with `notification.tenant-fallback.enabled`, DD-28), its `whatsapp` channel's Meta provider (the default provider when it is Meta, else the first one named `meta` or pointing at the Meta bean or class), the provider properties merged over the channel config, and the token from the `MetaCredentialsProvider` when there is one, otherwise from `access-token`.
The WABA id is the existing `waba-id` property (until now informational), or the one the `MetaCredentialsProvider` returns, which wins.
Without a WABA id the tenant is `NOT_CONNECTED`.

### Admin integration (`notification-core`)

`TemplateCatalog` gains three default methods; their defaults add nothing, so a 1.6.0 catalog behaves as before:

```java
default Optional<Object> preview(TemplateKey key, String content, Map<String, Object> model)  // empty
default Optional<Object> refresh(TemplateKey key, String content, Map<String, Object> model)  // preview(...)
default Map<String, Object> sampleModel(String content)                                       // empty
```

- `TemplateAdminService.preview` puts the catalog's payload into `TemplateCheckResult.payload`, next to the JSON in `text`.
  `validate` and therefore `publish` never ask the catalog: they must not wait on a provider.
  A catalog that throws leaves the payload `null`.
- `TemplateAdminService.refresh(key)` (new, `POST /admin/templates/{channel}/{templateId}/refresh`) fetches again what the catalog caches from outside for the layer's content (published override, else inherited content, else the draft) and for its draft, and returns the preview of that content with the layer's sample model.
  It writes nothing, so it works on read-only channels; a channel without a catalog is `INVALID_REQUEST` (400), a missing template `NOT_FOUND` (404).
- `get` seeds `sampleModel` from `catalog.sampleModel(content)` only when the draft, the published version and the `TemplateSampleProvider` give none.
- Writes stay refused with `READ_ONLY_CHANNEL` while `whatsapp` is not editable.

`WhatsAppTemplateCatalog` takes an optional source (`new WhatsAppTemplateCatalog(registry, source)`, `WhatsAppTemplateCatalog.of(registry, source)`).
With one, `preview` parses the binding (`WhatsAppTemplateCatalog.fromJson`, the store's reader, moved here), looks it up for the key's tenant and returns a `WhatsAppTemplatePreview`; `sampleModel` lists the binding's keys (header, body, then buttons) with empty values.
Without one it returns nothing, as in 1.6.0.

### Preview payload

```json
{
  "channel": "whatsapp", "name": "order_shipped", "language": "en",
  "lookup": "FOUND", "message": null,
  "definition": { "status": "PAUSED", "category": "UTILITY", "qualityRating": "RED",
                  "reason": "Paused by Meta; quality rating RED", "fetchedAt": "2026-12-06T13:18:14.625Z" },
  "header": { "format": "TEXT", "raw": "Order {{1}}", "rendered": "Order 1042", "segments": [
      { "type": "text", "text": "Order ", "index": null, "placeholder": null, "key": null, "value": null },
      { "type": "variable", "text": "1042", "index": 1, "placeholder": "{{1}}", "key": "orderNumber", "value": "1042" } ] },
  "body": { "format": null, "raw": "Hi {{1}}, order {{2}} is on its way. {{3}}",
            "rendered": "Hi Asha, order 1042 is on its way. {{3}}", "segments": [ "..." ] },
  "footer": { "format": null, "raw": "Example Shop", "rendered": "Example Shop", "segments": [ "..." ] },
  "buttons": [ { "index": 0, "type": "URL", "text": "Track", "url": "https://shop.example/t/{{1}}",
                 "resolvedUrl": "https://shop.example/t/ABC123", "phoneNumber": null,
                 "variable": "trackingToken", "value": "ABC123", "urlSegments": [ "..." ] } ],
  "variables": { "ok": false,
    "header": { "part": "header", "buttonIndex": null, "bound": 1, "expected": 1, "ok": true, "missing": [], "unused": [] },
    "body": { "part": "body", "buttonIndex": null, "bound": 2, "expected": 3, "ok": false, "missing": [ "{{3}}" ], "unused": [] },
    "buttons": [ { "part": "button", "buttonIndex": 0, "bound": 1, "expected": 1, "ok": true, "missing": [], "unused": [] } ] }
}
```

- Binding variable `i` (from 0) of the header or body fills `{{i+1}}` of that part, as on the send path; the variable of the binding button at index `n` fills the dynamic suffix of the URL button at position `n`.
- Concatenating the `text` of the segments gives `rendered`.
  A placeholder without a value (absent or empty in the model) keeps `{{n}}` as its text, so a UI can highlight it.
- `resolvedUrl` is always present for a URL button: the approved URL when there is no suffix or no value.
- `variables` compares, per part, how many variables the binding gives (`bound`) with how many placeholders the approved text has (`expected`), lists the placeholders without a variable (`missing`, including named placeholders such as `{{first_name}}`, which a positional binding cannot fill) and the variables without a placeholder (`unused`).
  Buttons are checked for every URL button and for every binding button that points at no button or names `url` for a button that is not one.
- Only a `url` binding fills a URL button's suffix, as on the send path, where other button types send their own parameter; a binding of another type at a URL button's index is reported as unused and leaves `{{1}}` missing.
- Without a definition (`lookup` other than `FOUND`) only `channel`, `name`, `language`, `lookup` and `message` are set and `buttons` is empty.

### Enabling

`MetaTemplateDefinitionAutoConfiguration` registers the resolver and the source when all of these hold:

- `whatsapp-provider-meta` is on the classpath;
- a template store exists (`notification.template.store.type=memory|jdbc`, or a store bean), which the admin service needs;
- some tenant's Meta provider properties (or its WhatsApp channel config) set `waba-id`, or `notification.whatsapp.meta.template-definitions.enabled=true` (for a `MetaCredentialsProvider` that supplies the WABA id);
- `notification.whatsapp.meta.template-definitions.enabled` is not `false`.

`notification.whatsapp.meta.template-definitions.cache-ttl` and `.cache-max-size` tune the cache.
A `WhatsAppTemplateDefinitionSource` bean replaces the source, a `MetaTemplateConnectionResolver` bean the resolver.
`WhatsAppChannelAutoConfiguration` hands the source to the catalog when there is exactly one.
The standalone server reads the WABA id from `WHATSAPP_META_WABA_ID`.

## Alternatives considered

- **A WhatsApp field on `TemplateCheckResult` or `TemplateDetail`.**
  `notification-core` cannot reference WhatsApp types, and new record components break the canonical constructors; the existing untyped `payload` already carries the push renderer's structured content.
- **A new `business-account-id` property.**
  `waba-id` already exists in the same place with the same meaning; a second name for it would invite configurations that disagree.
- **Fetching definitions in `get`.**
  `get` is called for every row an editor opens and would wait on Meta; the preview is where the wording is needed, and `get` only gains the sample model keys.
  Revised in 1.7.1 (see the addendum): to seed the sample model with Meta's examples, `get` makes the same cached lookup the preview makes, and only when nothing else provides a sample model.
- **Listing all templates of the account.**
  An admin needs the template behind one binding; a list adds paging over hundreds of templates for no current use, and the SPI can grow a default `list` method later.
- **Following Meta's `next` link.**
  It is an absolute URL from the response; building the next page from the configured base URL and the cursor keeps the token on one host.
- **Caching `UNAVAILABLE`.**
  An editor who fixes a token or waits out an outage would keep seeing the error until the TTL passed.

## Consequences

- With a WABA id and a template store, the WhatsApp preview shows the approved wording with the sample values, the approval state and a variable check, and a refresh endpoint re-reads Meta.
- Hosts without the WABA id (or without the Meta module or a store) get identical results from every admin call: no payload, no seeded sample model, no network call.
- The send path is unchanged: it neither reads nor waits on definitions.
- Meta is called at most once per TTL per account, template and language while lookups succeed or find nothing, plus one call per explicit refresh, each lookup reading up to 20 pages.
  While Meta fails, every preview asks again, because `UNAVAILABLE` is not cached.
- The call needs the `whatsapp_business_management` permission on the token, which a sending-only token may lack; a lookup that reaches Meta then shows `UNAVAILABLE` with Meta's message.
  The cache key has no token, so a tenant whose token lacks the permission can still be served an entry another tenant on the same account cached.
- A custom `MetaHttpTransport` that ignored the request method now has to honour `GET`.

## Testing

- `MetaTemplateDefinitionSourceTest` (loopback Graph stub): a stalled transport abandoned at the deadline, a lookup that started before a refresh not writing back, a resolver returning null, approved with every component and button type, exact name and language among similar templates, paused with a reason, rejected and unknown statuses, not found (cached), pagination on the configured host with the cursor encoded, the page limit, 401 (not cached, token absent from logs and messages), 500, an echoed token scrubbed, a timeout bounded by the connection timeout, connection refused, a non-list answer, not connected, a failing resolver, TTL expiry, refresh, evict and evictAll.
- `PropertiesMetaTemplateConnectionResolverTest`: static properties, no WABA id or token, tenant fallback, a credentials provider and its WABA id, provider selection by name, bean name and class, a disabled channel, channel config merged under the provider, invalid settings.
- `MetaTemplateDefinitionAutoConfigurationTest`: the source with a WABA id and a store end to end through the admin service (preview, cache, refresh), none without a WABA id (1.6.0 preview), none without a store, `enabled` both ways, user beans backing the defaults off.
- `WhatsAppTemplatePreviewTest`: segments with a header variable, the URL suffix, a quick-reply binding at a URL button, values missing, the 6-against-7 mismatch with `{{7}}` missing, unused variables, named placeholders, media headers, buttons without a binding, outcomes without a definition.
- `WhatsAppTemplateCatalogDefinitionsTest`: lookups for the layer's tenant, refresh, a throwing source, content that is not a binding, the sample model, no source, `fromJson`, the auto-configured admin service with a source bean.
- `TemplateAdminServiceCatalogPreviewTest`: payload on preview only, never on validate or invalid JSON, a failing catalog, refresh of effective and draft content, refusals, the seeded sample model, a 1.6.0 catalog unchanged.
- `TemplateAdminControllerTest`: the refresh endpoint (200, 404, 400).
- `WhatsAppTemplatePreviewRestTest` (standalone server, loopback Graph API): the preview JSON over REST, refresh, and the 1.6.0 preview without `WHATSAPP_META_WABA_ID`.

## Addendum (1.7.1): Meta's example values as sample values

### Context

The seeded sample model held the binding's keys with empty values, so in a sample-values view every placeholder showed as `{{n}}` until an editor typed something.
Meta keeps example values on each approved template, submitted with it for review, and returns them inside `components`:
`example.header_text` on a text header (a list, one value per placeholder), `example.body_text` on the body (a list holding one list of values in placeholder order), and `example` on a URL button (a list with one full example URL).

### Decision

- **No new Graph field.**
  `components` already returns each component with its `example`; the requested `fields` stay as they are, since Graph refuses a call that names an unknown field.
- **The definition keeps the examples.**
  `WhatsAppTemplateDefinition` gains `bodyExamples` (after `body`), `Header` gains `examples`, and `Button` gains `example`, the URL suffix only: the example URL without the static text before (and after) `{{1}}`, or the example as it is when it does not start with that text.
  The 1.7.0 canonical constructors stay as overloads that pass no examples.
  Named body examples (`body_text_named_params`) and media header handles are not read: a binding is positional, and a media header has no text to fill.
- **The sample model.**
  `TemplateCatalog` gains `default Map<String, Object> sampleModel(TemplateKey key, String content)`, which returns `sampleModel(content)`; `TemplateAdminService.get` now calls this one, so a catalog can answer per tenant.
  `WhatsAppTemplateCatalog` looks the binding up for the key's tenant (through the same cache as the preview) and maps the keys to the examples by position: header variable `i` to header example `i`, body variable `i` to body example `i`, a `url` binding button's variable to the example suffix of the URL button at its index.
  A key with no example, and every key when the lookup is not `FOUND` or fails, keeps the empty value; a key bound twice takes its first non-empty example; examples past the binding's variables are left out.
  Precedence in `get` is unchanged around it: the draft's or the published sample model, then the `TemplateSampleProvider`, then the catalog.
- **The preview.**
  A placeholder with a binding variable shows the model's value when it is not empty, otherwise Meta's example for that placeholder, otherwise `{{n}}`.
  A placeholder without a binding variable keeps showing `{{n}}`, so the variable check stays visible, even when Meta has an example for it.
  Every variable segment and every button gains `example` (Meta's example, shown or not) and `sampleSource`: `model` when the value came from the model the preview was given, `meta-example` when it came from Meta's example, `null` when nothing was shown.
  The preview cannot tell a stored sample model from one a caller typed, since the admin UI sends back what `get` returned; a UI that wants to mark untouched examples compares `value` with `example`.
  The existing fields keep their meaning; `value` of a segment or button filled from an example is that example.

```json
{ "type": "variable", "text": "Priya", "index": 1, "placeholder": "{{1}}", "key": "candidateName",
  "value": "Priya", "example": "Priya", "sampleSource": "meta-example" }
```

### Consequences

- Hosts change nothing: with a definition source, `get` returns the examples as the sample model, and a preview without values shows them.
- `get` of a WhatsApp binding without a stored sample model now waits on a definition lookup when the cache is cold; it is the lookup the preview makes next, so Meta is not called more often, but while Meta fails `get` and the preview each wait up to the provider timeout.
- `refresh(key)` no longer seeds its sample model from the catalog: that seed would read the cached definition before the refresh drops it and show stale examples.
  It uses the stored sample model or the `TemplateSampleProvider`'s, and the preview fills the rest from the definition it has just fetched again (`sampleSource` `meta-example`).
- Record patterns over `WhatsAppTemplateDefinition`, `Header`, `Button`, `Segment` or `ButtonPreview` must name the new components; constructors and accessors are source compatible.

### Testing

- `MetaTemplateDefinitionSourceTest`: header, body and URL examples read from an approved template, examples in other shapes (a flat `body_text`, a media handle, a URL without placeholder, a copy-code example) and absent, the URL suffix derivation.
- `WhatsAppTemplatePreviewTest`: examples filling a preview without values (absent and empty), a model value winning, a placeholder without a binding variable keeping `{{n}}` next to its example, fewer examples than variables.
- `WhatsAppTemplateCatalogDefinitionsTest`: the keyed sample model by position with more examples than variables, keys without examples, empty values for `NOT_FOUND`, `UNAVAILABLE`, `NOT_CONNECTED`, a null answer and a throwing source, the admin service seeding and previewing examples end to end.
- `TemplateAdminServiceCatalogPreviewTest`: the keyed sample model for the layer, below a stored one, a failing catalog, and refresh never reading the catalog seed while keeping a stored model.
- `WhatsAppTemplateCatalogDefinitionsTest` and `WhatsAppTemplatePreviewRestTest`: examples changed at Meta between two lookups; refresh shows the new ones.
- `WhatsAppTemplatePreviewRestTest`: the seeded sample model and `example` / `sampleSource` over REST with one Meta call.
