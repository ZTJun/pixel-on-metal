package com.pixelonmetal.bridge;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PomBridgeTest {

    @TempDir
    Path emptyDir;

    @AfterEach
    void clearNativesDir() {
        System.clearProperty("pom.natives.dir");
    }

    @Test
    void initFailsWhenNativesDirEmpty() {
        System.setProperty("pom.natives.dir", emptyDir.toString());
        assertFalse(PomBridge.init());
        assertEquals(PomBridge.State.FAILED, PomBridge.state());
    }

    @Test
    void checkReadyThrowsWhenNotReady() {
        assertThrows(PomNativeException.class, PomBridge::checkReady);
    }
}
