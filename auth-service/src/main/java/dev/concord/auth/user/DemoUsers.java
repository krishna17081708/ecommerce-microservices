package dev.concord.auth.user;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Demo log-ins for the seeded wallets (payment-service db/seed): the user id IS the customer id, so alice's orders are
 * paid from cust-alice's wallet. Done in code rather than a Flyway seed so no password hash sits in the repository.
 */
@Component
@ConditionalOnProperty(prefix = "concord.auth.demo-users", name = "enabled", havingValue = "true")
class DemoUsers implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoUsers.class);

    private final AccountService accounts;
    private final String password;

    DemoUsers(AccountService accounts, @Value("${concord.auth.demo-users.password}") String password) {
        this.accounts = accounts;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        accounts.ensureUser("cust-alice", "alice@concord.test", password, Role.CUSTOMER);
        accounts.ensureUser("cust-bob", "bob@concord.test", password, Role.CUSTOMER);
        accounts.ensureUser("cust-broke", "broke@concord.test", password, Role.CUSTOMER);
        // M9: the operator of the admin dashboard. Role ADMIN: the gateway lets only this role reach /api/admin/**.
        // It has no wallet (it never orders), and rule 6 only counts CUSTOMER accounts.
        accounts.ensureUser("admin-ops", "admin@concord.test", password, Role.ADMIN);
        log.info("Demo users ready: alice@concord.test, bob@concord.test, broke@concord.test, admin@concord.test");
    }
}
