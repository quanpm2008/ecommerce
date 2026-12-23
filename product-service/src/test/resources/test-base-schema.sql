-- Base schema assumed by V1..V6 migrations when running on a clean Testcontainers PostgreSQL instance.
CREATE TABLE IF NOT EXISTS categories (
    category_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    category_name varchar(150) NOT NULL,
    status varchar(20) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS products (
    product_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    seller_id uuid NOT NULL,
    category_id uuid NOT NULL,
    product_name varchar(255) NOT NULL,
    description text,
    price_vnd bigint NOT NULL,
    status varchar(20) NOT NULL,
    media jsonb NOT NULL DEFAULT '[]'::jsonb,
    removal_reason varchar(1000),
    removed_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS reviews (
    review_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    product_id uuid NOT NULL,
    customer_id uuid NOT NULL,
    order_item_id uuid NOT NULL,
    rating integer NOT NULL,
    content varchar(1000),
    media_metadata jsonb DEFAULT '[]'::jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_reviews_order_item UNIQUE (order_item_id),
    CONSTRAINT uq_reviews_customer_product UNIQUE (customer_id, product_id)
);
