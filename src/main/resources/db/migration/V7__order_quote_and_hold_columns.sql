ALTER TABLE customer_orders ADD COLUMN business_id UUID REFERENCES business(id);
ALTER TABLE customer_orders ADD COLUMN quote_id UUID REFERENCES quote(id);
ALTER TABLE customer_orders ADD COLUMN version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0);
ALTER TABLE customer_orders ADD COLUMN pending_reason VARCHAR(64);
ALTER TABLE customer_orders ADD COLUMN currency CHAR(3) NOT NULL DEFAULT 'USD' CHECK (CHAR_LENGTH(currency) = 3);

CREATE UNIQUE INDEX uq_customer_orders_quote_id ON customer_orders(quote_id);
CREATE INDEX idx_customer_orders_business_id ON customer_orders(business_id);
