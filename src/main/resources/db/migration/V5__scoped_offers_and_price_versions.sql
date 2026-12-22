CREATE TABLE business (
  id UUID PRIMARY KEY,
  slug VARCHAR(64) NOT NULL UNIQUE,
  name VARCHAR(160) NOT NULL,
  stock_authority VARCHAR(16) NOT NULL DEFAULT 'LOCAL'
    CHECK (stock_authority IN ('LOCAL', 'EXTERNAL')),
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

INSERT INTO business (id, slug, name, stock_authority) VALUES
  ('11111111-1111-4111-8111-111111111101', 'common-ground', 'Common Ground', 'LOCAL'),
  ('11111111-1111-4111-8111-111111111102', 'harbor-goods', 'Harbor Goods', 'LOCAL');

CREATE TABLE offer (
  id UUID PRIMARY KEY,
  business_id UUID NOT NULL REFERENCES business(id),
  product_id UUID REFERENCES products(id),
  sku VARCHAR(120) NOT NULL,
  title VARCHAR(160) NOT NULL,
  state VARCHAR(16) NOT NULL CHECK (state IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
  version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0),
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (business_id, sku)
);

CREATE INDEX idx_offer_business_state ON offer(business_id, state);
CREATE INDEX idx_offer_product_id ON offer(product_id);

CREATE TABLE price_version (
  id UUID PRIMARY KEY,
  offer_id UUID NOT NULL REFERENCES offer(id) ON DELETE CASCADE,
  currency CHAR(3) NOT NULL CHECK (CHAR_LENGTH(currency) = 3),
  unit_price_minor BIGINT NOT NULL CHECK (unit_price_minor >= 0),
  effective_from TIMESTAMP WITH TIME ZONE NOT NULL,
  effective_to TIMESTAMP WITH TIME ZONE,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CHECK (effective_to IS NULL OR effective_to > effective_from)
);

CREATE INDEX idx_price_version_offer_currency ON price_version(offer_id, currency, effective_from);

ALTER TABLE synthetic_sessions
  ADD COLUMN business_id UUID REFERENCES business(id);

INSERT INTO offer (id, business_id, product_id, sku, title, state, version)
SELECT p.id,
       CAST('11111111-1111-4111-8111-111111111101' AS UUID),
       p.id,
       p.slug,
       p.name,
       CASE WHEN p.available THEN 'PUBLISHED' ELSE 'ARCHIVED' END,
       1
FROM products p
WHERE NOT EXISTS (SELECT 1 FROM offer o WHERE o.id = p.id);

INSERT INTO price_version (id, offer_id, currency, unit_price_minor, effective_from, effective_to)
SELECT p.id,
       p.id,
       'USD',
       p.price_minor,
       p.created_at,
       NULL
FROM products p
WHERE NOT EXISTS (SELECT 1 FROM price_version pv WHERE pv.offer_id = p.id);
