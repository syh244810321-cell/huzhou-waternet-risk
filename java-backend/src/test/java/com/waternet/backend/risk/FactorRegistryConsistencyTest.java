package com.waternet.backend.risk;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * D1 硬约束：各维度满分之和必须等于声明总分，且因子 key 唯一、可被根因/解释命中。
 */
class FactorRegistryConsistencyTest {

    @Test
    void dimensionMaxMatchesDeclaredTotals() {
        assertEquals(30.0, FactorRegistry.dimensionMax(FactorRegistry.BASIC), 0.001);
        assertEquals(25.0, FactorRegistry.dimensionMax(FactorRegistry.HYDRAULIC), 0.001);
        assertEquals(25.0, FactorRegistry.dimensionMax(FactorRegistry.OPERATIONS), 0.001);
        assertEquals(20.0, FactorRegistry.dimensionMax(FactorRegistry.ENVIRONMENT), 0.001);
        assertEquals(100.0, FactorRegistry.totalMax(), 0.001);
    }

    @Test
    void keysAreUniqueAndComplete() {
        assertEquals(19, FactorRegistry.all().size());
        Set<String> keys = new HashSet<>();
        for (FactorRegistry.FactorDefinition def : FactorRegistry.all()) {
            assertFalse(def.key().isBlank());
            assertFalse(def.label().isBlank());
            assertFalse(keys.contains(def.key()), "重复因子 key: " + def.key());
            keys.add(def.key());
        }
    }

    @Test
    void scoringFactorsAllResolveFromRegistry() {
        for (FactorRegistry.FactorDefinition def : FactorRegistry.all()) {
            assertEquals(def, FactorRegistry.get(def.key()));
        }
    }
}