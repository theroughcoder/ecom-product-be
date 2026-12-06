CREATE EXTENSION IF NOT EXISTS vector;

-- Optional: allow descriptions longer than 255 chars (must come before search_tsv)
ALTER TABLE products ALTER COLUMN description TYPE text;

ALTER TABLE products
    ADD COLUMN IF NOT EXISTS embedding   vector(384),
    ADD COLUMN IF NOT EXISTS embedded_at timestamptz,
    ADD COLUMN IF NOT EXISTS updated_at  timestamptz NOT NULL DEFAULT now();

-- Bump updated_at only when searchable text changes (not on embedding writes)
CREATE OR REPLACE FUNCTION products_touch_updated_at() RETURNS trigger AS $$
BEGIN
  IF (NEW.name, NEW.category, NEW.description)
     IS DISTINCT FROM (OLD.name, OLD.category, OLD.description) THEN
    NEW.updated_at := now();
END IF;
RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_products_updated_at ON products;
CREATE TRIGGER trg_products_updated_at
    BEFORE UPDATE ON products FOR EACH ROW EXECUTE FUNCTION products_touch_updated_at();

ALTER TABLE products ADD COLUMN IF NOT EXISTS search_tsv tsvector
    GENERATED ALWAYS AS (
    setweight(to_tsvector('english', coalesce(name, '')), 'A') ||
    setweight(to_tsvector('english', coalesce(category, '')), 'B') ||
    setweight(to_tsvector('english', coalesce(description, '')), 'C')
    ) STORED;