-- Auth service schema (docs/design.md, section 6). Never edit after commit; add V2__... instead.

-- id is VARCHAR(64), like customer_id in the other services, because it IS the customer id everywhere else:
-- the gateway forwards it as X-Customer-Id. New users get a UUID; the demo users keep the seeded wallet ids (cust-alice).
CREATE TABLE users (
    id            VARCHAR(64)  NOT NULL,
    email         VARCHAR(254) NOT NULL,  -- stored lower-case; 254 = longest valid address
    password_hash VARCHAR(100) NOT NULL,  -- BCrypt, never the password
    role          VARCHAR(20)  NOT NULL,
    created_at    DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_users_email (email),
    CONSTRAINT chk_users_role CHECK (role IN ('CUSTOMER', 'ADMIN'))
);
