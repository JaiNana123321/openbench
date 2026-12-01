package edu.cwru.openbench.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import edu.cwru.openbench.OpenBenchApplication;
import edu.cwru.openbench.PostgresTest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;

class ProxyProfileCheckTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withInitializer(started -> {
                // The test must simulate an unset variable even on a configured production host.
                started.getEnvironment().getPropertySources()
                        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                started.getEnvironment().getPropertySources()
                        .remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
            })
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(ProxyProfileCheck.class);

    @Test
    void missingTrustedProxiesStopsTheFullApplication() {
        var environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        assertThatThrownBy(() -> new SpringApplicationBuilder(OpenBenchApplication.class)
                .environment(environment).profiles("prod", "proxy")
                .properties("server.port=0", "openbench.jobs.enabled=false",
                        "spring.datasource.url=" + PostgresTest.POSTGRES.getJdbcUrl(),
                        "spring.datasource.password=openbench_app",
                        "spring.flyway.user=" + PostgresTest.POSTGRES.getUsername(),
                        "spring.flyway.password=" + PostgresTest.POSTGRES.getPassword())
                .run()).rootCause().isInstanceOf(IllegalStateException.class)
                .hasMessage(ProxyProfileCheck.MESSAGE);
    }

    @Test
    void missingTrustedProxiesFailsTheStartUp() {
        context.withPropertyValues("spring.profiles.active=prod,proxy").run(started -> {
            assertThat(started).hasFailed();
            assertThat(started.getStartupFailure()).rootCause()
                    .isInstanceOf(IllegalStateException.class).hasMessage(ProxyProfileCheck.MESSAGE);
        });
    }

    @Test
    void blankTrustedProxiesFailsTheStartUp() {
        context.withPropertyValues("spring.profiles.active=prod,proxy", "OPENBENCH_TRUSTED_PROXIES=  ")
                .run(started -> {
                    assertThat(started).hasFailed();
                    assertThat(started.getStartupFailure()).rootCause().hasMessage(ProxyProfileCheck.MESSAGE);
                });
    }

    @Test
    void malformedTrustedProxiesFailsTheStartUp() {
        context.withPropertyValues("spring.profiles.active=prod,proxy", "OPENBENCH_TRUSTED_PROXIES=[")
                .run(started -> assertThat(started.getStartupFailure())
                        .hasStackTraceContaining(ProxyProfileCheck.MESSAGE));
    }

    @Test
    void explicitTrustedProxiesStartsWithHttpAndSecureCookies() {
        context.withPropertyValues("spring.profiles.active=prod,proxy", "OPENBENCH_TRUSTED_PROXIES=127\\.0\\.0\\.1")
                .run(started -> {
                    assertThat(started).hasNotFailed().hasSingleBean(ProxyProfileCheck.class);
                    var environment = started.getEnvironment();
                    assertThat(environment.getProperty("server.port")).isEqualTo("8080");
                    assertThat(environment.getProperty("server.ssl.enabled")).isEqualTo("false");
                    assertThat(environment.getProperty("server.forward-headers-strategy")).isEqualTo("native");
                    assertThat(environment.getProperty("server.tomcat.remoteip.internal-proxies"))
                            .isEqualTo("127\\.0\\.0\\.1");
                    assertThat(environment.getProperty("server.servlet.session.cookie.secure")).isEqualTo("true");
                });
    }

    @Test
    void prodAndDemoDoNotRequireTrustedProxies() {
        for (String profile : new String[] {"prod", "demo"}) {
            context.withPropertyValues("spring.profiles.active=" + profile)
                    .run(started -> assertThat(started).hasNotFailed().doesNotHaveBean(ProxyProfileCheck.class));
        }
    }
}
