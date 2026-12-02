package com.byd.extend.artwork;

import android.app.Application;
import android.os.Process;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Resolve actual framework methods; no provider responses or permissions are substituted. */
@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class MusicArtworkProviderApiTest {
    @Test @Config(sdk = 29)
    public void androidTenResolvesLegacyQueryAndSelectionUpdate() throws Exception {
        MusicArtworkWorker.ProviderMethods methods = new MusicArtworkWorker.ProviderMethods();
        assertTrue(methods.legacy);
        assertSame(String.class, methods.query.getParameterTypes()[0]);
        assertSame(String[].class, methods.update.getParameterTypes()[4]);
        assertNull(methods.attribution());
    }

    @Test @Config(sdk = 32)
    public void modernProviderKeepsActualExecutorAttribution() throws Exception {
        MusicArtworkWorker.ProviderMethods methods = new MusicArtworkWorker.ProviderMethods();
        assertFalse(methods.legacy);
        Object caller = methods.attribution();
        assertEquals(Process.myUid(), methods.callerType.getMethod("getUid").invoke(caller));
        assertSame(android.os.Bundle.class, methods.update.getParameterTypes()[3]);
    }

    @Test @Config(sdk = 30)
    public void androidElevenResolvesTaggedPackageWithBundleUpdate() throws Exception {
        MusicArtworkWorker.ProviderMethods methods = new MusicArtworkWorker.ProviderMethods();
        assertFalse(methods.legacy);
        assertTrue(methods.tagged);
        assertNull(methods.attribution());
        assertEquals("java.lang.String+attributionTag", methods.callerName());
        Object[] arguments = methods.arguments(null, android.net.Uri.parse("content://test/item"),
                new android.content.ContentValues(), null);
        assertEquals(methods.update.getParameterCount(), arguments.length);
        assertNull(arguments[0]);
        assertNull(arguments[1]);
        assertSame(android.os.Bundle.class, methods.update.getParameterTypes()[4]);
    }
}
