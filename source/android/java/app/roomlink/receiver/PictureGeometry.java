package app.roomlink.receiver;

import java.io.DataInputStream;
import java.io.IOException;

final class PictureGeometry {
    static final int FIT = 0, FILL = 1, STRETCH = 2;
    final int frameWidth, frameHeight, left, top, width, height;

    PictureGeometry(int frameWidth, int frameHeight, int left, int top, int width, int height) {
        this.frameWidth = frameWidth;
        this.frameHeight = frameHeight;
        this.left = left;
        this.top = top;
        this.width = width;
        this.height = height;
    }

    static PictureGeometry read(DataInputStream input, int[] mode, boolean hasArea) throws IOException {
        int x = 0, y = 0, w = mode[0], h = mode[1];
        if (hasArea) {
            x = input.readUnsignedShort();
            y = input.readUnsignedShort();
            w = input.readUnsignedShort();
            h = input.readUnsignedShort();
            if (w < 2 || h < 2 || x + w > mode[0] || y + h > mode[1])
                throw new IOException("The PC sent invalid picture dimensions.");
        }
        return new PictureGeometry(mode[0], mode[1], x, y, w, h);
    }

    // Size and position the full video surface around its active picture, not its encoder padding.
    int[] layout(int viewportWidth, int viewportHeight, int fit, int zoom) {
        double sx = (double) viewportWidth / width;
        double sy = (double) viewportHeight / height;
        if (fit == FIT) sx = sy = Math.min(sx, sy);
        if (fit == FILL) sx = sy = Math.max(sx, sy);
        sx *= zoom / 100.0;
        sy *= zoom / 100.0;
        return new int[] {
            (int) Math.round(frameWidth * sx), (int) Math.round(frameHeight * sy),
            (int) Math.round((viewportWidth - width * sx) / 2 - left * sx),
            (int) Math.round((viewportHeight - height * sy) / 2 - top * sy)
        };
    }
}
