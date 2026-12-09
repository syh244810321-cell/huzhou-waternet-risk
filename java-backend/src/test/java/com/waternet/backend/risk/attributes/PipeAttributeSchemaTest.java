package com.waternet.backend.risk.attributes;

import com.waternet.backend.common.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-5 属性白名单：字段唯一、类型解析、范围校验与前后值比较。 */
class PipeAttributeSchemaTest {

    @Test
    void fieldsAreUniqueAndResolvable() {
        assertFalse(PipeAttributeSchema.fields().isEmpty());
        Set<String> keys = new HashSet<>();
        for (PipeAttributeSchema.FieldDef def : PipeAttributeSchema.fields()) {
            assertFalse(def.field().isBlank());
            assertFalse(def.sourceKey().isBlank());
            assertFalse(def.label().isBlank());
            assertTrue(keys.add(def.field()), "重复字段: " + def.field());
            assertEquals(def, PipeAttributeSchema.find(def.field()));
        }
        assertNull(PipeAttributeSchema.find("ageYears"), "管龄由建成年份动态计算，不开放修订");
        assertNull(PipeAttributeSchema.find("unknown"));
    }

    @Test
    void normalizeAcceptsValidValues() {
        PipeAttributeSchema.FieldDef pressure = PipeAttributeSchema.find("pressureMpa");
        assertEquals(0.35, (Double) PipeAttributeSchema.normalize(pressure, "0.35"), 0.0001);

        PipeAttributeSchema.FieldDef installYear = PipeAttributeSchema.find("installYear");
        assertEquals(1974, PipeAttributeSchema.normalize(installYear, "1974"));

        PipeAttributeSchema.FieldDef material = PipeAttributeSchema.find("material");
        assertEquals("球墨铸铁", PipeAttributeSchema.normalize(material, " 球墨铸铁 "));
        assertNull(PipeAttributeSchema.normalize(material, "   "));
    }

    @Test
    void normalizeRejectsInvalidValues() {
        PipeAttributeSchema.FieldDef pressure = PipeAttributeSchema.find("pressureMpa");
        assertThrows(BusinessException.class, () -> PipeAttributeSchema.normalize(pressure, "abc"));
        assertThrows(BusinessException.class, () -> PipeAttributeSchema.normalize(pressure, "-1"));
        assertThrows(BusinessException.class, () -> PipeAttributeSchema.normalize(pressure, "11"));

        PipeAttributeSchema.FieldDef diameter = PipeAttributeSchema.find("diameterMm");
        assertThrows(BusinessException.class, () -> PipeAttributeSchema.normalize(diameter, "12.5"));

        PipeAttributeSchema.FieldDef installYear = PipeAttributeSchema.find("installYear");
        assertThrows(BusinessException.class, () -> PipeAttributeSchema.normalize(installYear, null));

        PipeAttributeSchema.FieldDef material = PipeAttributeSchema.find("material");
        assertThrows(BusinessException.class,
                () -> PipeAttributeSchema.normalize(material, "铸".repeat(51)));
    }

    @Test
    void currentValueFollowsScoringSource() {
        PipeAttributeSchema.FieldDef installYear = PipeAttributeSchema.find("installYear");
        assertEquals(1974, PipeAttributeSchema.currentValue(installYear, Map.of("JSNF", 1999), 1974));

        PipeAttributeSchema.FieldDef pressure = PipeAttributeSchema.find("pressureMpa");
        assertEquals(0.35, (Double) PipeAttributeSchema.currentValue(pressure, Map.of("PRESS", "0.35"), null), 0.0001);
        assertNull(PipeAttributeSchema.currentValue(pressure, Map.of(), null));
        assertNull(PipeAttributeSchema.currentValue(pressure, Map.of("PRESS", "bad"), null));
    }

    @Test
    void sameValueComparesNumbersByMagnitude() {
        assertTrue(PipeAttributeSchema.sameValue(0.35, 0.35));
        assertTrue(PipeAttributeSchema.sameValue(1974, 1974));
        assertFalse(PipeAttributeSchema.sameValue(0.35, 0.36));
        assertFalse(PipeAttributeSchema.sameValue(null, "x"));
        assertTrue(PipeAttributeSchema.sameValue(null, null));
        assertTrue(PipeAttributeSchema.sameValue("球墨铸铁", "球墨铸铁"));
    }

    @Test
    void displayDropsTrailingZeros() {
        assertEquals("0.35", PipeAttributeSchema.display(0.35));
        assertEquals("1974", PipeAttributeSchema.display(1974));
        assertEquals("球墨铸铁", PipeAttributeSchema.display("球墨铸铁"));
        assertNull(PipeAttributeSchema.display(null));
    }
}