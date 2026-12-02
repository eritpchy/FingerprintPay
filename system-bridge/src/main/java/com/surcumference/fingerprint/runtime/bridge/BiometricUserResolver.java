package com.surcumference.fingerprint.runtime.bridge;

import android.content.Context;
import android.os.Process;

public final class BiometricUserResolver {
    private BiometricUserResolver() { }

    public static int credentialOwner(Context context, int user) throws ReflectiveOperationException {
        if (Process.myUid() != Process.SYSTEM_UID || user < 0 || context == null)
            throw new SecurityException("System identity required");
        Object manager = context.getSystemService(Context.USER_SERVICE);
        if (manager == null) throw new IllegalStateException("User service unavailable");
        Object info = Reflection.call(manager, "getUserInfo", new Class<?>[]{int.class}, user);
        if (info == null || !Boolean.TRUE.equals(Reflection.call(info, "isEnabled")))
            throw new IllegalStateException("Target user unavailable");
        int owner = (Integer) Reflection.call(manager, "getCredentialOwnerProfile", new Class<?>[]{int.class}, user);
        Object ownerInfo = Reflection.call(manager, "getUserInfo", new Class<?>[]{int.class}, owner);
        if (owner < 0 || ownerInfo == null || !Boolean.TRUE.equals(Reflection.call(ownerInfo, "isEnabled")))
            throw new IllegalStateException("Credential owner unavailable");
        return owner;
    }
}
