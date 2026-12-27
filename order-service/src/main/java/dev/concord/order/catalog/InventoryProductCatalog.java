package dev.concord.order.catalog;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Calls {@code GET /products?ids=a,b} on the Inventory service (that endpoint is built in M2).
 *
 * <p>Short timeouts on purpose: if Inventory is slow, the customer gets a quick 503 instead of a request that hangs
 * and ties up a server thread.
 */
@Component
public class InventoryProductCatalog implements ProductCatalog {

    private static final ParameterizedTypeReference<List<ProductInfo>> PRODUCT_LIST = new ParameterizedTypeReference<>() {
    };

    private final RestClient restClient;

    public InventoryProductCatalog(@Value("${concord.inventory.base-url}") String baseUrl,
                                   @Value("${concord.inventory.timeout:2s}") Duration timeout) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(timeout);
        requestFactory.setReadTimeout(timeout);
        this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(requestFactory).build();
    }

    @Override
    public Map<String, ProductInfo> findByIds(Collection<String> productIds) {
        try {
            List<ProductInfo> products = restClient.get()
                    .uri(uri -> uri.path("/products").queryParam("ids", String.join(",", productIds)).build())
                    .retrieve()
                    .body(PRODUCT_LIST);
            return products == null ? Map.of()
                    : products.stream().collect(Collectors.toMap(ProductInfo::id, Function.identity()));
        } catch (RestClientException e) {
            throw new CatalogUnavailableException("Inventory service unavailable", e);
        }
    }
}
