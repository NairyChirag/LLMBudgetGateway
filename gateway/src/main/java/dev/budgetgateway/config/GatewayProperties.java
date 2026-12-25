package dev.budgetgateway.config;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("gateway")
public record GatewayProperties(
        String adminToken,
        boolean budgetEnforced,
        Duration providerDeadline,
        Duration connectTimeout,
        Duration holdTtl,
        Duration retryDelayMin,
        Duration retryDelayMax,
        int defaultMaxTokens,
        int maxBodyBytes,
        Map<String, ProviderConfig> providers,
        List<ModelConfig> models) {

    public record ProviderConfig(String baseUrl, String apiKey, boolean enabled) {
    }

    public record ModelConfig(String name, List<TargetConfig> targets) {
    }

    /** Prices are nano-dollars per token. */
    public record TargetConfig(String provider, String model, long inputPrice, long outputPrice) {
    }

    public GatewayProperties {
        require(adminToken != null && !adminToken.isBlank(), "set GATEWAY_ADMIN_TOKEN");
        require(holdTtl.compareTo(providerDeadline) > 0,
                "hold-ttl must be longer than provider-deadline, or a live call could outlast its hold");
        require(!retryDelayMin.isNegative() && retryDelayMax.compareTo(retryDelayMin) >= 0,
                "retry-delay-max must not be below retry-delay-min");
        for (ModelConfig model : models) {
            require(!model.targets().isEmpty() && model.targets().size() <= 2,
                    "model " + model.name() + " needs one or two targets");
            for (TargetConfig target : model.targets()) {
                require(providers.containsKey(target.provider()), "unknown provider " + target.provider());
                require(target.inputPrice() > 0 && target.outputPrice() > 0,
                        "model " + model.name() + " needs a price for every target");
            }
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }
}
