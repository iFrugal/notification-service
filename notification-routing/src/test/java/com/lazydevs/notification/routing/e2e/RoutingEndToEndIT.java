package com.lazydevs.notification.routing.e2e;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.channel.EmailProvider;
import com.lazydevs.notification.api.channel.PushProvider;
import com.lazydevs.notification.api.channel.RenderedContent;
import com.lazydevs.notification.api.model.EmailRecipient;
import com.lazydevs.notification.api.model.NotificationRequest;
import com.lazydevs.notification.api.model.PushRecipient;
import com.lazydevs.notification.api.model.SendResult;
import com.lazydevs.notification.api.routing.ChannelGate;
import com.lazydevs.notification.api.routing.DispatchFilter;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStatus;
import com.lazydevs.notification.api.routing.DispatchStore;
import com.lazydevs.notification.api.routing.GateContext;
import com.lazydevs.notification.api.routing.GateKind;
import com.lazydevs.notification.api.routing.GateResult;
import com.lazydevs.notification.api.routing.RecipientResolver;
import com.lazydevs.notification.api.routing.ResolvedRecipient;
import com.lazydevs.notification.routing.EventRouter;
import com.lazydevs.notification.store.jdbc.JdbcDispatchStore;
import com.lazydevs.notification.store.jdbc.JdbcOutboxEventSource;
import com.lazydevs.notification.store.jdbc.JdbcStoreSchema;
import com.lazydevs.notification.store.jdbc.JdbcStoreTables;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.util.ClassUtils;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The whole path as an application gets it: YAML rules, the auto-configured
 * router, the JDBC outbox source, the JDBC dispatch store and the real send
 * path with in-memory providers, on PostgreSQL. An {@code ORDER_SHIPPED} row
 * written to the outbox ends as one sent email and one sent push.
 */
@Testcontainers(disabledWithoutDocker = true)
class RoutingEndToEndIT {

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcClient jdbc;

    static final List<NotificationRequest> EMAILS = new CopyOnWriteArrayList<>();
    static final List<RenderedContent> EMAIL_CONTENT = new CopyOnWriteArrayList<>();
    static final List<RenderedContent> PUSH_CONTENT = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void startDatabase() {
        postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"));
        postgres.start();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        dataSource = new HikariDataSource(config);
        jdbc = JdbcClient.create(dataSource);
        JdbcStoreSchema.postgresql(JdbcStoreTables.defaults()).statements().forEach(sql -> jdbc.sql(sql).update());
        jdbc.sql("CREATE SCHEMA app").update();
        jdbc.sql("""
                CREATE TABLE app.outbox (
                    id         BIGSERIAL PRIMARY KEY,
                    tenant_id  TEXT,
                    event_type TEXT        NOT NULL,
                    event_key  TEXT,
                    payload    JSONB       NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
                )""").update();
    }

    @AfterAll
    static void stopDatabase() {
        dataSource.close();
        postgres.stop();
    }

    /**
     * Every notification auto-configuration on the test classpath. The health indicators are left
     * out: this classpath has no actuator, and a runner given classes (not names read by ASM) would
     * have to load their HealthIndicator signatures to evaluate them.
     */
    private static AutoConfigurations notificationAutoConfigurations() {
        ClassLoader loader = RoutingEndToEndIT.class.getClassLoader();
        return AutoConfigurations.of(ImportCandidates.load(AutoConfiguration.class, loader).getCandidates().stream()
                .filter(name -> name.startsWith("com.lazydevs.notification."))
                .filter(name -> !name.endsWith("NotificationHealthAutoConfiguration"))
                .map(name -> ClassUtils.resolveClassName(name, loader))
                .toArray(Class<?>[]::new));
    }

    private static PropertySource<?> yaml() {
        try {
            return new YamlPropertySourceLoader().load("routing-e2e", new ClassPathResource("routing-e2e.yml"))
                    .getFirst();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void insert(String type, String payload) {
        jdbc.sql("INSERT INTO app.outbox (tenant_id, event_type, event_key, payload) VALUES"
                        + " ('shop-1', :type, 'order-42', CAST(:payload AS JSONB))")
                .param("type", type).param("payload", payload).update();
    }

    @Test
    void orderShippedInTheOutbox_isSentByEmailAndPush() {
        new ApplicationContextRunner()
                .withConfiguration(notificationAutoConfigurations())
                .withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(yaml()))
                .withUserConfiguration(ShopConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).getBean(DispatchStore.class).isInstanceOf(JdbcDispatchStore.class);
                    assertThat(context).hasSingleBean(JdbcOutboxEventSource.class);
                    assertThat(context.getBean(EventRouter.class).routedEventTypes())
                            .containsExactlyInAnyOrder("ORDER_SHIPPED", "PAYMENT_FAILED");

                    insert("ORDER_SHIPPED", "{\"orderId\": \"order-42\", \"carrier\": \"ACME Freight\"}");
                    insert("PAYMENT_FAILED", "{\"orderId\": \"order-43\"}");
                    insert("ORDER_CANCELLED", "{\"orderId\": \"order-44\"}");

                    DispatchStore store = context.getBean(DispatchStore.class);
                    await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(
                            store.list(DispatchFilter.ofStatus(DispatchStatus.SENT)))
                            .extracting(DispatchRecord::channel)
                            .containsExactlyInAnyOrder(Channel.EMAIL, Channel.PUSH));

                    List<DispatchRecord> all = store.list(DispatchFilter.all());
                    assertThat(all).extracting(DispatchRecord::eventType, DispatchRecord::channel,
                                    DispatchRecord::status)
                            .containsExactlyInAnyOrder(
                                    org.assertj.core.groups.Tuple.tuple("ORDER_SHIPPED", Channel.EMAIL,
                                            DispatchStatus.SENT),
                                    org.assertj.core.groups.Tuple.tuple("ORDER_SHIPPED", Channel.PUSH,
                                            DispatchStatus.SENT),
                                    org.assertj.core.groups.Tuple.tuple("PAYMENT_FAILED", Channel.EMAIL,
                                            DispatchStatus.SHADOW));
                    DispatchRecord email = all.stream()
                            .filter(r -> r.channel() == Channel.EMAIL && r.status() == DispatchStatus.SENT)
                            .findFirst().orElseThrow();
                    assertThat(email.eventId()).isEqualTo("app.outbox:1");
                    assertThat(email.tenantId()).isEqualTo("shop-1");
                    assertThat(email.providerMessageId()).isEqualTo("email-1");
                    assertThat(email.attempts()).isEqualTo(1);
                    assertThat(email.expiresAt()).isEqualTo(email.occurredAt().plus(Duration.ofHours(24)));

                    assertThat(EMAILS).singleElement().satisfies(request -> {
                        assertThat(request.getIdempotencyKey()).isEqualTo("app.outbox:1:EMAIL:customer-7");
                        assertThat(request.getTenantId()).isEqualTo("shop-1");
                    });
                    assertThat(EMAIL_CONTENT.getFirst().subject()).isEqualTo("Order order-42 has shipped");
                    assertThat(EMAIL_CONTENT.getFirst().preferredBody())
                            .contains("Hello Sam, your order order-42 is on its way with ACME Freight.");
                    assertThat(PUSH_CONTENT.getFirst().subject()).isEqualTo("Order order-42 shipped");

                    // Every routed row ends processed and the watermark passes all three.
                    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(jdbc.sql(
                            "SELECT low_watermark FROM notification_outbox_cursor WHERE consumer = 'notifications'")
                            .query(Long.class).single()).isEqualTo(3L));
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class ShopConfiguration {

        @Bean
        DataSource dataSource() {
            return dataSource;
        }

        /** The shop's customer directory: order-42 belongs to customer-7. */
        @Bean
        RecipientResolver recipientResolver() {
            return (event, channel) -> switch (channel) {
                case EMAIL -> List.of(new ResolvedRecipient("customer-7",
                        new EmailRecipient("customer-7", "sam@example.com", null, null, null, null), "en-GB",
                        Map.of("firstName", "Sam")));
                case PUSH -> List.of(ResolvedRecipient.of("customer-7", new PushRecipient("customer-7",
                        "device-token-1", null, null, null, null, null, null, null, null, null)));
                default -> List.of();
            };
        }

        /** A named gate on the push channel; allows everything in this test. */
        @Bean
        ChannelGate quietHours() {
            return new ChannelGate() {
                @Override
                public String id() {
                    return "quiet-hours";
                }

                @Override
                public GateKind kind() {
                    return GateKind.PREFERENCE;
                }

                @Override
                public GateResult evaluate(GateContext context) {
                    return GateResult.allow();
                }
            };
        }

        @Bean
        EmailProvider memoryEmailProvider() {
            return new EmailProvider() {
                @Override
                public String getProviderName() {
                    return "memory";
                }

                @Override
                public void configure(Map<String, Object> properties) {
                    // nothing to configure
                }

                @Override
                public SendResult send(NotificationRequest request, RenderedContent content) {
                    EMAILS.add(request);
                    EMAIL_CONTENT.add(content);
                    return SendResult.success("email-" + EMAILS.size());
                }
            };
        }

        @Bean
        PushProvider memoryPushProvider() {
            return new PushProvider() {
                @Override
                public String getProviderName() {
                    return "memory";
                }

                @Override
                public void configure(Map<String, Object> properties) {
                    // nothing to configure
                }

                @Override
                public SendResult send(NotificationRequest request, RenderedContent content) {
                    PUSH_CONTENT.add(content);
                    return SendResult.success("push-" + PUSH_CONTENT.size());
                }
            };
        }
    }
}
