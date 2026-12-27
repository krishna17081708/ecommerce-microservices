-- Demo catalogue for local runs and the frontend. Lives in db/seed, a separate Flyway location, so a production setup
-- can leave it out by not listing classpath:db/seed in spring.flyway.locations.
INSERT INTO products (id, name, price, currency, available, updated_at) VALUES
    ('tshirt-blue',   'Blue T-shirt',        999.00,  'INR', 50,  UTC_TIMESTAMP(6)),
    ('cap-black',     'Black Cap',           499.00,  'INR', 30,  UTC_TIMESTAMP(6)),
    ('mug-concord',   'Concord Coffee Mug',  349.00,  'INR', 100, UTC_TIMESTAMP(6)),
    ('hoodie-grey',   'Grey Hoodie',         1999.00, 'INR', 10,  UTC_TIMESTAMP(6)),
    ('sneakers-flash','Flash-sale Sneakers', 2499.00, 'INR', 5,   UTC_TIMESTAMP(6));
