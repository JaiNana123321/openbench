package edu.cwru.openbench.members;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Installs the first Administrator only while no Member, even an inactive one, exists. */
@Component
@EnableConfigurationProperties(InitialAdminProperties.class)
class InitialAdminRunner implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(InitialAdminRunner.class);

    private final InitialAdminProperties initial;
    private final MemberRepository members;
    private final MemberService service;
    private final Validator validator;

    InitialAdminRunner(InitialAdminProperties initial, MemberRepository members, MemberService service,
            Validator validator) {
        this.initial = initial;
        this.members = members;
        this.service = service;
        this.validator = validator;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (initial.username() == null && initial.password() == null) {
            return;
        }
        if (initial.username() == null || initial.password() == null) {
            throw new IllegalStateException("OPENBENCH_INITIAL_ADMIN_USERNAME and OPENBENCH_INITIAL_ADMIN_PASSWORD "
                    + "must both be set or both be unset.");
        }
        if (members.count() != 0) {
            LOG.warn("OPENBENCH_INITIAL_ADMIN_* variables are set and ignored because Members already exist; "
                    + "unset them after the first start. No password has been changed.");
            return;
        }
        validate(NewMember.class, "username", initial.username(), "USERNAME");
        validate(NewMember.class, "password", initial.password(), "PASSWORD");
        validate(NewMember.class, "name", initial.name(), "NAME");
        validate(NewMember.class, "email", initial.memberEmail(), "EMAIL");
        validate(TeamName.class, "name", initial.team(), "TEAM");
        service.createInitialAdministrator(initial);
    }

    private <T> void validate(Class<T> type, String field, String value, String variable) {
        // Never include rejected values or constraint exceptions: either can expose credentials.
        var violations = validator.validateValue(type, field, value);
        if (!violations.isEmpty()) {
            String rules = violations.stream().map(ConstraintViolation::getMessage).sorted()
                    .collect(Collectors.joining("; "));
            throw new IllegalStateException("OPENBENCH_INITIAL_ADMIN_" + variable + " " + rules + ".");
        }
    }
}
