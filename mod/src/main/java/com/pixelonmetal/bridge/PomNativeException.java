package com.pixelonmetal.bridge;

/** JNI/native 层错误。携带 native 侧线程局部错误码。 */
public class PomNativeException extends RuntimeException {
    private final int nativeCode;

    public PomNativeException(String message) {
        this(message, 0);
    }

    public PomNativeException(String message, int nativeCode) {
        super(message);
        this.nativeCode = nativeCode;
    }

    public int nativeCode() {
        return nativeCode;
    }
}
