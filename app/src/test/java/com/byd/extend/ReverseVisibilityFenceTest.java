package com.byd.extend;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReverseVisibilityFenceTest {
    @Test public void cancellationBlocksPendingRevealBeforeUiHide() {
        ReverseVisibilityFence fence = new ReverseVisibilityFence();
        fence.prepare(7);
        assertTrue(fence.permits(7));
        fence.cancel(7);
        assertFalse(fence.permits(7));
        fence.prepare(7);
        assertFalse(fence.permits(7));
    }

    @Test public void staleCancellationDoesNotBlockNewRequest() {
        ReverseVisibilityFence fence = new ReverseVisibilityFence();
        fence.prepare(Integer.MAX_VALUE);
        fence.cancel(Integer.MAX_VALUE);
        fence.prepare(1);
        fence.cancel(Integer.MAX_VALUE);
        assertThrows(IllegalArgumentException.class, () -> fence.prepare(0));
        assertTrue(fence.permits(1));
        assertFalse(fence.permits(Integer.MAX_VALUE));
    }
}
