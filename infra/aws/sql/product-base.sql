-- Fresh-database Product base, executed as product_app. Flyway V1-V6 run afterward.
CREATE TABLE categories (
    category_id uuid PRIMARY KEY,
    category_name varchar(150) NOT NULL,
    status varchar(255) NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);

CREATE TABLE products (
    product_id uuid PRIMARY KEY,
    seller_id uuid NOT NULL,
    category_id uuid NOT NULL REFERENCES categories(category_id),
    product_name varchar(255) NOT NULL,
    description text,
    price_vnd bigint NOT NULL,
    status varchar(255) NOT NULL,
    media jsonb NOT NULL,
    removal_reason varchar(1000),
    removed_at timestamptz,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);

CREATE TABLE reviews (
    review_id uuid PRIMARY KEY,
    product_id uuid NOT NULL,
    customer_id uuid NOT NULL,
    order_item_id uuid NOT NULL,
    rating integer NOT NULL,
    content varchar(1000),
    media_metadata jsonb,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uq_reviews_order_item UNIQUE (order_item_id),
    CONSTRAINT uq_reviews_customer_product UNIQUE (customer_id, product_id)
);
CREATE INDEX idx_reviews_product_id ON reviews (product_id);
CREATE INDEX idx_reviews_customer_id ON reviews (customer_id);
