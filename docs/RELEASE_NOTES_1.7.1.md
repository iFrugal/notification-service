# notification-service 1.7.1

1.7.1 builds on 1.7.0: everything in the [1.7.0 release notes](./RELEASE_NOTES_1.7.0.md) applies.
The WhatsApp template preview now starts from the example values Meta stores on each approved template, instead of showing `{{1}}`, `{{2}}` until an editor types sample values (DD-45 addendum).
Nothing changes for applications without a WhatsApp template definition source, and nothing changes on the send path.

## Fixes

- **Sample values from Meta's examples.**
  `TemplateAdminService.get` of a WhatsApp binding without a stored sample model returns the binding's keys with Meta's example values, mapped by placeholder position: header variable `i` to header example `i`, body variable `i` to body example `i`, a `url` button variable to the example of the URL's dynamic suffix.
  Keys without an example stay empty; when the template is not found or cannot be read, every value stays empty, as in 1.7.0.
- **Previews fill empty values from the examples.**
  A placeholder whose value in the preview model is absent or empty shows Meta's example; a non-empty value from the model wins.
  A placeholder without a binding variable still shows `{{n}}`, so the variable check stays visible.
- **Refresh shows the examples Meta has now.**
  `TemplateAdminService.refresh(key)` previews with the stored sample model (or the `TemplateSampleProvider`'s) and no longer seeds one from the catalog, which would have read the cached definition before the refresh dropped it.

## API additions and compatibility

No type, method or constructor was removed or changed; every new record component comes with an overload of the 1.7.0 constructor.

- `whatsapp-core`:
  `WhatsAppTemplateDefinition` gains `bodyExamples()`, `Header` gains `examples()`, `Button` gains `example()` (the URL suffix only).
  `WhatsAppTemplatePreview.Segment` and `ButtonPreview` gain `example()` and `sampleSource()` (`model`, `meta-example` or `null`); the constants are `WhatsAppTemplatePreview.SAMPLE_SOURCE_MODEL` and `SAMPLE_SOURCE_META_EXAMPLE`.
  `WhatsAppTemplateCatalog` implements `sampleModel(TemplateKey, String)`.
- `whatsapp-provider-meta`: `MetaTemplateDefinitionSource` reads `example.header_text`, `example.body_text` and a URL button's `example` from the `components` it already requested; the Graph `fields` are unchanged.
- `notification-core`: `TemplateCatalog` gains `default Map<String, Object> sampleModel(TemplateKey key, String content)`, which returns `sampleModel(content)`; `TemplateAdminService.get` calls it.
- The preview JSON gains `example` and `sampleSource` on every segment and button; existing fields keep their names and meaning, and the `value` of a placeholder filled from an example is that example.

## Upgrading

- Bump the version; no configuration changes.
- Record patterns that deconstruct `WhatsAppTemplateDefinition`, `Header`, `Button`, `Segment` or `ButtonPreview` must name the new components.
- `get` of a WhatsApp binding without a stored sample model now makes the definition lookup the preview makes next (cached for `cache-ttl`); on a cold cache while Meta is slow it waits up to the provider `timeout`.
- A UI that wants to mark example values can read `sampleSource`, or compare `value` with `example` for a model seeded by `get`.

## Design

- [DD-45: WhatsApp template definitions in the admin preview, addendum 1.7.1](./design-decisions/45-whatsapp-template-definitions-in-the-preview.md#addendum-171-metas-example-values-as-sample-values)
