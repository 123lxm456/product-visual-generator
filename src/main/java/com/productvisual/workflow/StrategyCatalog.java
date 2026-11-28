package com.productvisual.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.productvisual.common.BusinessException;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class StrategyCatalog {
    private final Map<String, JsonNode> categories = new LinkedHashMap<>();
    private final Map<String, JsonNode> strategies = new LinkedHashMap<>();
    public StrategyCatalog(ObjectMapper json) throws IOException {
        var resolver = new PathMatchingResourcePatternResolver();
        for (var resource : resolver.getResources("classpath*:catalog/categories/*.json")) {
            try (var in = resource.getInputStream()) { JsonNode node = json.readTree(in); categories.put(node.path("id").asText(), node); }
        }
        for (var resource : resolver.getResources("classpath*:catalog/strategies/*.json")) {
            try (var in = resource.getInputStream()) { JsonNode node = json.readTree(in); strategies.put(node.path("id").asText(), node); }
        }
        if (categories.size() != 8 || strategies.size() != 7) throw new IllegalStateException("Incomplete product catalog");
    }
    public JsonNode strategy(String category) {
        JsonNode definition = categories.get(category);
        if (definition == null) throw new BusinessException(422, "UNKNOWN_CATEGORY", "模型返回未知商品分类");
        if (!definition.path("supported").asBoolean()) throw new BusinessException(422, "UNSUPPORTED_PRODUCT", "暂不支持服装商品");
        return strategies.get(definition.path("strategy_id").asText());
    }
    public String promptCatalog() { return categories.values().toString(); }

    public String prompt(ProductSpec spec, JsonNode panel, int number) {
        String[] shots = {"oblique view at eye level, asymmetric live action, medium wide, product lower right",
                "strict side view at product level, medium distance, product upper center",
                "overhead, wide view, diagonal arrangement, product lower left",
                "high angle, environmental wide, foreground depth, product off center left",
                "low angle, medium tight full-product framing, centered campaign hero"};
        return "Photorealistic premium commercial product image. Vertical 2:3. Uploaded pixels are the sole product authority. "
                + "Preserve exactly " + spec.itemCount() + " primary product(s), silhouette, topology, proportions, brand placement and all visible components. "
                + "Never invent hidden parts, additional products, logos or text. Keep all observed edges in frame with breathing room. "
                + "Do not turn background props into product components. Product: " + spec.name() + ". " + spec.description()
                + ". Materials: " + spec.materials() + ". Details: " + spec.details() + ". Mandatory: " + spec.preserve()
                + ". Excluded context: " + spec.excludedContext() + ". Source visibility limits: " + spec.visibilityLimits()
                + ". Assigned unique shot " + number + "/5: " + shots[number - 1]
                + ". Whenever a human appears, use the same adult East Asian model, straight dark shoulder-length hair and neutral clothing. "
                + "Panel purpose: " + panel.path("scene_prompt_en").asText() + ". Background: " + panel.path("backdrop_en").asText()
                + ". Composition: " + panel.path("composition_en").asText() + ". Lighting: " + panel.path("lighting_en").asText()
                + ". Style grammar (never copy its product): " + panel.path("style_reference_en").asText("")
                + ("mirror".equals(panel.path("id").asText()) ? ". Place a single side-profile person and product exclusively in the right half, leave the left half empty; no generated reflection. A deterministic reflection will be composed later." : "");
    }
}
