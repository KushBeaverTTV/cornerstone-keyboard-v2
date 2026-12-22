package com.cornerstone.keyboard.ime;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import org.pytorch.executorch.DType;
import org.pytorch.executorch.Tensor;

/**
 * DType.BOOL input tensor for ExecuTorch Android 1.5.1. The library's fromBlob overloads have no
 * BOOL variant and the Tensor constructor is Kotlin-internal (public on the JVM), so this lives in
 * Java. Native code reads dtypeJniCode() and getRawDataBuffer(); the buffer must be direct.
 */
final class BoolTensor extends Tensor {
    private final ByteBuffer data;

    BoolTensor(ByteBuffer data, long[] shape) {
        super(shape);
        if (!data.isDirect()) throw new IllegalArgumentException("BoolTensor needs a direct ByteBuffer");
        this.data = data;
    }

    @Override
    public DType dtype() {
        return DType.BOOL;
    }

    @Override
    public Buffer getRawDataBuffer() {
        return data;
    }
}
