package com.byd.extend;

/** Surface negotiated with the OEM camera owner before the detector allocates its reader. */
enum MotionInputLayout {
    HIGH(4123, 3840, 2600), LOW_DOMAIN(4123, 2560, 1920), LOW(3124, 2560, 1920);

    final int index, width, height;

    MotionInputLayout(int index, int width, int height) {
        this.index = index;
        this.width = width;
        this.height = height;
    }

    static MotionInputLayout resolve(String tag, int stripWidth, int stripHeight,
            String study, String camera, String board) {
        if (stripWidth == 7680 && stripHeight == 1300) return HIGH;
        if (PanoramaSource.lowStrip(tag, stripWidth, stripHeight)) {
            // OEM compares the property strings directly, including two empty strings.
            return "7325L".equals(board) || study != null && study.equals(camera) ? LOW_DOMAIN : LOW;
        }
        throw new IllegalStateException("unsupported Motion source " + tag + " " + stripWidth + "x" + stripHeight);
    }

    long wireValue() { return ((long) width << 32) | index; }

    static MotionInputLayout decode(long value) {
        for (MotionInputLayout layout : values()) if (layout.wireValue() == value) return layout;
        throw new IllegalArgumentException("unknown Motion layout " + value);
    }

}
