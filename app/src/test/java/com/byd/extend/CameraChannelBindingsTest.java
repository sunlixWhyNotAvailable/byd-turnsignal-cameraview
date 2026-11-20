package com.byd.extend;

import static org.junit.Assert.*;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

public class CameraChannelBindingsTest {
    @Test public void swapsPreserveEveryOtherSlotAndReachAllPermutations() {
        Set<CameraChannelBindings> visited = new HashSet<>();
        visit(CameraChannelBindings.DEFAULT, visited);
        assertEquals(24, visited.size());
        for (String corrupt : new String[]{null, "", "1123", "0123", "43210", "4 12"})
            assertEquals(CameraChannelBindings.DEFAULT, CameraChannelBindings.decode(corrupt));
    }

    private void visit(CameraChannelBindings current, Set<CameraChannelBindings> visited) {
        if (!visited.add(current)) return;
        assertEquals(current, CameraChannelBindings.decode(current.toString()));
        for (int direct : new int[]{0, 3124, 4123}) assertEquals(direct, current.physical(direct));
        int[] packedSlots = {4, 1, 2, 3};
        for (int direction = 0; direction < 4; direction++)
            assertEquals(current.physical(packedSlots[direction]), packedSlots[current.packedCell(direction)]);
        for (int slot = 1; slot <= 4; slot++) {
            assertEquals(slot, current.direction(current.physical(slot)));
            for (int physical = 1; physical <= 4; physical++) {
                CameraChannelBindings next = current.assign(slot, physical);
                assertEquals(physical, next.physical(slot));
                int other = current.direction(physical);
                assertEquals(current.physical(slot), next.physical(other));
                for (int i = 1; i <= 4; i++)
                    if (i != slot && i != other) assertEquals(current.physical(i), next.physical(i));
                visit(next, visited);
            }
        }
    }

    @Test public void frontRightExchangeSelectsTheSamePictureForDirectAndRecordedDirections() {
        String[] physical = {"panorama", "rear scene", "left scene", "right scene", "front scene"};
        String[] packedTopDown = {"front scene", "rear scene", "left scene", "right scene"};
        CameraChannelBindings swap = CameraChannelBindings.DEFAULT.assign(4, 3);
        String[] expected = {"right scene", "rear scene", "left scene", "front scene"};
        for (int direction = 0; direction < 4; direction++) {
            assertEquals(expected[direction], physical[swap.physical(MotionDirectionIcon.sourceIndexFor(direction))]);
            float[] uv = new float[16];
            swap.writePackedTransform(direction, uv);
            int x = (int) (2 * (.5f * uv[0] + uv[12]));
            int y = (int) (2 * (1 - (.5f * uv[5] + uv[13])));
            assertEquals(expected[direction], packedTopDown[y * 2 + x]);
        }
    }

    @Test public void configurationUpdateKeepsSessionAndOriginalClipLayout() throws Exception {
        MotionConfig old = MotionConfig.parse("{\"enabled\":true,\"order\":\"2,0,3,1\"}");
        MotionConfig next = MotionConfig.parse(new org.json.JSONObject(old.toJson())
                .put(CameraChannelBindings.KEY, "1243").toString());
        MotionSessionRuntime runtime = new MotionSessionRuntime();
        runtime.configure(java.util.UUID.randomUUID().toString().replace("-", ""), old);
        assertEquals(MotionSessionRuntime.Change.NONE, runtime.updateInPlaceConfig(next, 15L));
        assertArrayEquals(old.cameraOrder, next.cameraOrder);
        assertEquals(0, old.channels.packedCell(0));
        assertEquals(3, next.channels.packedCell(0));
        assertEquals(next.channels, MotionConfig.parse(next.toJson()).cameraConfig().channels);
    }
}
