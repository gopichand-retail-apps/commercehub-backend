CREATE TABLE quote (
  id UUID PRIMARY KEY,
  business_id UUID NOT NULL REFERENCES business(id),
  owner_session_id UUID REFERENCES synthetic_sessions(id),
  cart_hash CHAR(64) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  currency CHAR(3) NOT NULL CHECK (CHAR_LENGTH(currency) = 3),
  subtotal_minor BIGINT NOT NULL CHECK (subtotal_minor >= 0),
  discount_minor BIGINT NOT NULL CHECK (discount_minor >= 0),
  shipping_minor BIGINT NOT NULL CHECK (shipping_minor >= 0),
  tax_minor BIGINT NOT NULL CHECK (tax_minor >= 0),
  total_minor BIGINT NOT NULL CHECK (total_minor >= 0),
  tax_basis_points SMALLINT NOT NULL CHECK (tax_basis_points BETWEEN 0 AND 10000),
  promo_code VARCHAR(32),
  state VARCHAR(16) NOT NULL CHECK (state IN ('ACTIVE', 'CONSUMED', 'SUPERSEDED', 'EXPIRED')),
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE quote_line (
  id UUID PRIMARY KEY,
  quote_id UUID NOT NULL REFERENCES quote(id) ON DELETE CASCADE,
  product_id UUID REFERENCES products(id),
  offer_id UUID NOT NULL REFERENCES offer(id),
  price_version_id UUID NOT NULL REFERENCES price_version(id),
  slug VARCHAR(120) NOT NULL,
  name VARCHAR(160) NOT NULL,
  image_url VARCHAR(1000) NOT NULL,
  quantity INTEGER NOT NULL CHECK (quantity > 0),
  unit_price_minor BIGINT NOT NULL CHECK (unit_price_minor >= 0),
  subtotal_minor BIGINT NOT NULL CHECK (subtotal_minor >= 0),
  discount_minor BIGINT NOT NULL CHECK (discount_minor >= 0),
  tax_minor BIGINT NOT NULL CHECK (tax_minor >= 0),
  line_total_minor BIGINT NOT NULL CHECK (line_total_minor >= 0)
);

CREATE INDEX idx_quote_lookup ON quote(owner_session_id, cart_hash, state, expires_at);
CREATE INDEX idx_quote_expires_at ON quote(expires_at);
CREATE INDEX idx_quote_line_quote_id ON quote_line(quote_id);
