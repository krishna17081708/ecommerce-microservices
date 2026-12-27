package dev.concord.order.catalog;

import java.util.Collection;
import java.util.Map;

/**
 * Looks up products in the Inventory service (decision D7). An interface, so tests can replace the HTTP call.
 */
public interface ProductCatalog {

    /** Returns the products that exist, keyed by id. Unknown ids are simply missing from the map. */
    Map<String, ProductInfo> findByIds(Collection<String> productIds);
}
