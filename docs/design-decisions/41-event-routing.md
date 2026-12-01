# Decision 41: Event routing

## Status: DECIDED

## Context

Until 1.4 the library only sent what a caller asked for: one `NotificationRequest`, one channel, one recipient.
An application that wants "when an order ships, email the customer and push to their phone" writes that fan-out itself, in every place that can ship an order.
The channel decisions (is push switched off in this environment, has this organisation turned the message off, did the customer opt out, does the customer have a phone number) end up copied into each caller, and nothing records why a person did not get a message.
The send also happens after the business transaction commits, in the request, with one attempt: a crash or a provider blip between commit and send loses the notification silently.

1.5.0 adds an opt-in routing layer: the application emits domain events, the library decides who gets what on which channel and records every decision, and a durable dispatcher sends them (DD-43).
Events come from an `EventSource`; the library ships a JDBC outbox source (DD-42) and a Kafka source.

## Decision

A new module, `notification-routing`, active only with `notification.routing.enabled=true`.
The SPIs and value types live in `notification-api` under `com.lazydevs.notification.api.routing`, so stores and sources in other modules implement them without depending on the router.
The starter does not pull the module; an application adds it explicitly.

### Event model

`NotificationEvent(id, type, tenantId, key, occurredAt, payload)`:

- `id` is globally unique and stable across redelivery; it is what makes routing idempotent.
- `type` is the rule key, for example `ORDER_SHIPPED`.
- `tenantId` (nullable) is passed to the resolver and stamped on every dispatch.
- `key` (nullable) is the entity the event is about.
- `occurredAt` is when it happened; a rule's `maxAge` counts from it.
- `payload` is an immutable map of the facts of the change, the base of every template model.

`id` and `type` must not be blank.
Payloads should carry ids and facts, not contact data: recipients are resolved fresh, and an outbox table full of addresses is a privacy liability.

### Sources and handlers

```java
public interface EventSource { void start(EventHandler handler); void stop(); String name(); }
public interface EventHandler {
    void handle(NotificationEvent event) throws Exception;
    default Optional<Set<String>> eventTypes() { return Optional.empty(); }
}
```

Delivery is at least once.
A source acknowledges (or marks processed) only after `handle` returned; on an exception it retries that event later with backoff and goes on with others.
`eventTypes()` lets a source skip events no rule routes; the router returns its rules' event types, and a skipped event counts as processed.
`EventSourceRunner` starts every `EventSource` bean with the router when the application starts and stops them when it stops.

### Rules

```yaml
notification:
  routing:
    enabled: true
    rules:
      - event-type: ORDER_SHIPPED
        mode: live            # or shadow
        mandatory: false
        max-age: PT24H
        attributes: { org-toggleable: true }
        channels:
          email: { template-id: order-shipped }
          push:  { template-id: order-shipped, gates: [quiet-hours] }
```

`RoutingRule(eventType, mode, mandatory, maxAge, attributes, channels)` with `ChannelRule(templateId, gates, attributes)`; channel keys are the existing `Channel` enum.
`RoutingRuleSource` supplies rules; the default reads `notification.routing.rules`, so rules live in `application.yml` or in a file it imports.
Rules of every source are validated together at startup, and every problem is reported in one failure: blank or duplicate event types, rules without channels, blank templates, blank, unknown or repeated gate ids, a non-positive `max-age`.

Rules are a list with an `event-type` field rather than a map keyed by type, because Spring Boot drops `_` from unbracketed map keys (`ORDER_SHIPPED` would bind as `ORDERSHIPPED`).

### Recipients

`RecipientResolver.resolve(event, channel)` returns `ResolvedRecipient(recipientKey, recipient, locale, model)`:

- `recipientKey` is the stable identity (a user id); with the event id and the channel it is the dispatch's unique key.
- `recipient` is the library's existing `Recipient` for the channel; a recipient of another channel is a resolver bug and fails the event.
- `model` is merged over the event payload for the template.

The host implements the resolver; how it scopes the lookup to `event.tenantId()` is its own business.
A resolver failure is thrown and the source retries the whole event.
Within one channel a second recipient with the same key is ignored.

### Gates

```java
public interface ChannelGate {
    String id(); GateKind kind(); GateResult evaluate(GateContext context);
    default boolean global() { return false; }
}
```

`GateKind` is `POLICY` (an operator or organisation rule) or `PREFERENCE` (a choice of the recipient).
`GateContext` carries the event, the rule, the channel, the channel rule and the recipient, and exposes the rule's free-form `attributes`, where host flags such as an organisation-toggle marker live; the library never reads them.

Order, per channel and recipient:

1. `channel-enabled`: `notification.routing.channels.<channel>.enabled` (default `true`).
2. `event-enabled`: `notification.routing.events.<type>.enabled` (default `true`).
   Event types are matched ignoring case and every character but letters and digits, so an unbracketed `ORDER_SHIPPED:` key still matches.
3. Global gates (`global()` true), in Spring `@Order`.
4. The channel rule's named gates, in the rule's order; a named gate that is also global already ran.
5. `reachable`: the recipient has an address for the channel (email `to`, a phone number, or any push target; a push user target counts, since devices are known only at send time).

A `mandatory` rule skips `PREFERENCE` gates and never `POLICY` gates.
The first deny wins and is recorded as `gate-id: reason`.
Gate ids are unique, not blank and may not reuse a built-in id; a duplicate fails startup.
A gate that throws fails the event, which is retried.

### Idempotent routing

For each event the router finds the rule (none: a no-op counted as `no_rule`), resolves recipients per channel, runs the gates, and writes one `DispatchRecord` per `(eventId, channel, recipientKey)` with `DispatchStore.recordAll`:

- `PENDING` when every gate allowed and the rule is live;
- `SHADOW` when the rule is in shadow mode (the gates still run, so a shadow run shows the skips too);
- `SKIPPED` with the deny reason otherwise.

`recordAll` inserts a record only when none exists for its key and never overwrites one.
Handling a redelivered event, or one whose acknowledgement was lost after the write, therefore changes nothing; it returns the records actually inserted, so metrics count each decision once.
The router returns, and the source acknowledges.

### Shadow mode

Moving an existing direct sender onto routing without double sends: emit the event while the direct call stays, run the rule in `shadow` and compare the `SHADOW` rows with what the direct call sent, then flip the rule to `live` and remove the direct call in the same release.
The idempotency key cannot protect this overlap, because the direct call has no event id.

### Observability

- `notification.routing.events{outcome}`: `routed`, `duplicate`, `no_rule`, `no_recipients`, `failed`.
- `notification.routing.decisions{channel,status,gate}`: one per newly recorded decision; `gate` is the denying gate or `none`.
- Log lines carry the event id, type and tenant; the router puts `eventId` and `tenantId` in the MDC.

Tags are bounded: no tenant, event id or recipient.

## What is not in this version, and why

- **No expression language in rules.**
  Conditions belong in code where they can be tested; a gate is a few lines of Java and has the whole event.
- **No delays, digests or quiet-hour scheduling.**
  They need a scheduler and a notion of "the same digest" that differs per product; a gate can deny, and `maxAge` drops a stale message instead of sending it late.
- **No cross-channel fallback or escalation** ("push, and email if push failed").
  That needs dispatch outcomes to feed back into routing, which turns a stateless decision into a workflow.
- **No database-editable rules.**
  A rule is coupled to the event payload and the template variables; an edit at runtime that points an event at a template with other variables fails silently in production.
  `RoutingRuleSource` keeps a store-backed source possible later without a router change.

## Consequences

### Positive

- One place decides and records who gets what, and why not.
- Adding a notification is one event, one rule and one template.
- Organisation switches and consent become gates instead of `if` statements in every caller.

### Negative

- A new opt-in module and an event contract per notification.
- Rules only change with a deploy.
- Recipients are resolved once, at routing time; an address changed between routing and dispatch is not picked up.
