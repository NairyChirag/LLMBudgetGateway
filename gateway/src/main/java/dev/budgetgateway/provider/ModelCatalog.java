package dev.budgetgateway.provider;

import dev.budgetgateway.config.GatewayProperties;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Model names the apps may use, each with its providers in the order they are tried. */
@Component
public class ModelCatalog {
    private final Map<String, List<ModelTarget>> models = new HashMap<>();

    ModelCatalog(GatewayProperties properties) {
        for (var model : properties.models()) {
            List<ModelTarget> usable = model.targets().stream()
                    .filter(t -> properties.providers().get(t.provider()).enabled())
                    .map(t -> new ModelTarget(t.provider(), t.model(), t.inputPrice(), t.outputPrice()))
                    .toList();
            if (!usable.isEmpty()) {
                models.put(model.name(), usable);
            }
        }
    }

    public boolean has(String model) {
        return models.containsKey(model);
    }

    public List<ModelTarget> targets(String model) {
        return models.get(model);
    }
}
