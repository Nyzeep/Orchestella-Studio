package io.github.nyzeep.orchestella.runtime.contract.display;

/**
 * Regions a reusable framebuffer slot missed while another slot was being decoded.
 * A reader can pin a slot for arbitrarily many updates, so retain bounded metadata.
 */
final class RfbSlotDamage {
    private static final int MAX_REGIONS = 32;
    private final Region[] regions = new Region[MAX_REGIONS];
    private int count;

    private static final class Region {
        int left, top, right, bottom;

        void set(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    void clear() {
        count = 0;
    }

    void add(int left, int top, int right, int bottom) {
        // Merge adjacent or overlapping changes only if the bounding box costs no more.
        // In particular, two distant cursor updates must not turn into a screen-sized copy.
        for (int i = 0; i < count; ) {
            Region r = regions[i];
            if (r.left <= left && r.top <= top && r.right >= right && r.bottom >= bottom) {
                return;
            }
            int x0 = Math.min(left, r.left);
            int y0 = Math.min(top, r.top);
            int x1 = Math.max(right, r.right);
            int y1 = Math.max(bottom, r.bottom);
            long mergedArea = (long) (x1 - x0) * (y1 - y0);
            long combinedArea = (long) (right - left) * (bottom - top)
                    + (long) (r.right - r.left) * (r.bottom - r.top);
            if (mergedArea > combinedArea) {
                i++;
                continue;
            }
            left = x0;
            top = y0;
            right = x1;
            bottom = y1;
            regions[i] = regions[--count];
            regions[count] = r;
        }
        if (count == MAX_REGIONS) {
            // Very fragmented damage falls back to one conservative bounding box.
            for (Region r : regions) {
                left = Math.min(left, r.left);
                top = Math.min(top, r.top);
                right = Math.max(right, r.right);
                bottom = Math.max(bottom, r.bottom);
            }
            count = 0;
        }
        if (regions[count] == null) regions[count] = new Region();
        regions[count++].set(left, top, right, bottom);
    }

    long copyMissing(byte[] source, byte[] target, int width,
            int incomingLeft, int incomingTop, int incomingRight, int incomingBottom) {
        long copied = 0;
        for (int i = 0; i < count; i++) {
            Region r = regions[i];
            if (incomingLeft <= r.left && incomingTop <= r.top
                    && incomingRight >= r.right && incomingBottom >= r.bottom) {
                continue;
            }
            int rowBytes = (r.right - r.left) * 4;
            int offset = (r.top * width + r.left) * 4;
            int bytes = (r.bottom - r.top) * rowBytes;
            if (rowBytes == width * 4) {
                System.arraycopy(source, offset, target, offset, bytes);
            } else {
                for (int y = r.top; y < r.bottom; y++, offset += width * 4) {
                    System.arraycopy(source, offset, target, offset, rowBytes);
                }
            }
            copied += bytes;
        }
        return copied;
    }
}
