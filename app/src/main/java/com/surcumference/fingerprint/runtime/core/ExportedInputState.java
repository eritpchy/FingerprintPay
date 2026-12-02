package com.surcumference.fingerprint.runtime.core;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

public final class ExportedInputState {
    private ExportedInputState() { }

    public static final class Result {
        public final PaymentSnapshot.InputState state;
        public final int length;
        Result(PaymentSnapshot.InputState state, int length) { this.state = state; this.length = length; }
    }
    public static PaymentSnapshot.InputState read(byte[] bytes, Set<String> inputViews) throws IOException {
        return inspect(bytes, inputViews).state;
    }
    public static Result inspect(byte[] bytes, Set<String> inputViews) throws IOException {
        if (inputViews == null || inputViews.isEmpty() || inputViews.size() > 16)
            return new Result(PaymentSnapshot.InputState.UNKNOWN, -1);
        Set<String> observed = new HashSet<>();
        int[] length = {0};
        ExportedViewReader.read(bytes, inputViews, java.util.Collections.singleton("text:mText"), (depth, address, fields) -> {
            String value = fields.get("text:mText");
            if (value == null || "null".equals(value)) return;
            observed.add(address); length[0] += value.length();
        });
        boolean complete = observed.equals(inputViews);
        PaymentSnapshot.InputState state = length[0] > 0 ? PaymentSnapshot.InputState.NONEMPTY
                : complete ? PaymentSnapshot.InputState.EMPTY : PaymentSnapshot.InputState.UNKNOWN;
        return new Result(state, complete && inputViews.size() == 1 ? length[0] : -1);
    }
}
