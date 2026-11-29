package ru.cherdakmd.chrdkenchants;

import java.util.Map;

/** Applies the same registry, config and item checks to a single decoded tool snapshot. */
final class MiningEnchantLevels {
    private MiningEnchantLevels() { }
    static int level(String material, Map<String,Integer> enchants, String id, EnchantsConfig config) {
        EnchantDef def=EnchantRegistry.byId(id);
        if (def == null || !config.isEnabled(id) || !def.supports(material)) return 0;
        return Math.clamp(enchants.getOrDefault(id,0),0,def.maxLevel());
    }
}
