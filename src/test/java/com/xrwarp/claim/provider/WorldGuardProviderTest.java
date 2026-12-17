package com.xrwarp.claim.provider;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** WorldEdit Location 构造器解析回归：真实 7.4.x 第一参是 Extent 而非 World。 */
final class WorldGuardProviderTest {

    public interface Extent { }

    public interface World extends Extent { }

    public static final class Location {
        public Location(Extent extent, double x, double y, double z) { }
    }

    public static final class WrongLocation {
        public WrongLocation(String text) { }
    }

    @Test
    void resolvesConstructorDeclaredWithSuperInterface() throws Exception {
        Constructor<?> ctor = WorldGuardProvider.findLocationConstructor(World.class, Location.class);
        assertNotNull(ctor, "第一参为 Extent 时也必须能解析");
        assertEquals(Location.class, ctor.getDeclaringClass());
        assertArrayEquals(new Class<?>[]{Extent.class, double.class, double.class, double.class},
                ctor.getParameterTypes());
    }

    @Test
    void rejectsLocationWithoutCoordinateConstructor() {
        assertNull(WorldGuardProvider.findLocationConstructor(World.class, WrongLocation.class));
    }

    @Test
    void rejectsNullInputs() {
        assertNull(WorldGuardProvider.findLocationConstructor(null, Location.class));
        assertNull(WorldGuardProvider.findLocationConstructor(World.class, null));
    }
}