package dev.concord.inventory.api;

import dev.concord.inventory.product.ProductRepository;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Arrays;
import java.util.List;

/**
 * Product catalogue.
 *
 * <ul>
 *   <li>{@code GET /products} — everything (the shop page).</li>
 *   <li>{@code GET /products?ids=a,b} — only those ids; this is what the Order service calls when pricing an order.
 *       Unknown ids are simply left out, and Order reports them to the customer.</li>
 *   <li>{@code GET /products/{id}} — one product, or 404.</li>
 * </ul>
 */
@RestController
@RequestMapping("/products")
public class ProductController {

    private static final int MAX_IDS = 50;

    private final ProductRepository products;

    public ProductController(ProductRepository products) {
        this.products = products;
    }

    @GetMapping
    public List<ProductResponse> list(@RequestParam(required = false) String ids) {
        if (ids == null) {
            return products.findAll(Sort.by("id")).stream().map(ProductResponse::from).toList();
        }
        List<String> wanted = Arrays.stream(ids.split(",")).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        if (wanted.size() > MAX_IDS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At most " + MAX_IDS + " ids per request");
        }
        return products.findAllById(wanted).stream().map(ProductResponse::from).toList();
    }

    @GetMapping("/{id}")
    public ProductResponse get(@PathVariable String id) {
        return products.findById(id).map(ProductResponse::from)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Product " + id + " not found"));
    }
}
