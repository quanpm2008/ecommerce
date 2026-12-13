-- Clean up obsolete AI Phase 1 vector table after migrating search and recommendations to OpenSearch.
DROP TABLE IF EXISTS product_embeddings;
