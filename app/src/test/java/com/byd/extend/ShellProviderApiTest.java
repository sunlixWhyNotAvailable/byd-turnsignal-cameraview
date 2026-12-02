package com.byd.extend;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Resolves real framework ABIs, without invoking a substituted content provider. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, application = android.app.Application.class)
public class ShellProviderApiTest {
    @Test public void androidElevenResolvesTaggedMediaAndSettingsCalls() throws Exception {
        Class<?> provider = Class.forName("android.content.IContentProvider");
        assertTrue(ShellProviderCaller.hasAttributionTag(String.class));
        assertEquals(6, ShellProviderCaller.method(provider, "query", String.class, true,
                android.net.Uri.class, String[].class, android.os.Bundle.class,
                Class.forName("android.os.ICancellationSignal")).getParameterCount());
        assertEquals(5, ShellProviderCaller.method(provider, "update", String.class, true,
                android.net.Uri.class, android.content.ContentValues.class, android.os.Bundle.class).getParameterCount());
        assertEquals(6, ShellProviderCaller.method(provider, "call", String.class, true,
                String.class, String.class, String.class, android.os.Bundle.class).getParameterCount());
        Object[] args = ShellProviderCaller.arguments(true, "com.android.shell", "authority", "method", "arg", null);
        assertEquals(6, args.length);
        assertEquals("com.android.shell", args[0]); assertNull(args[1]);
        assertEquals("authority", args[2]); assertEquals("arg", args[4]);
    }
}
