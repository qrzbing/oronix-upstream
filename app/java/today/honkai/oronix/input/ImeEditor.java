package today.honkai.oronix.input;

import java.nio.charset.StandardCharsets;

/** One committed text-input-v3 snapshot. A null editor means disabled. */
public final class ImeEditor {
    public final int winId, session;
    final int serial, hint, purpose, cause;
    /** Offsets are UTF-16 for Android. Null and an empty text field are distinct. */
    final String surrounding;
    final int cursor, anchor;
    public final int x, y, width, height;
    final int logicalWidth, logicalHeight;

    public ImeEditor(int winId, int session, int serial, int hint, int purpose,
                     byte[] surrounding, int cursorByte, int anchorByte, int cause,
                     int x, int y, int width, int height, int logicalWidth, int logicalHeight) {
        if (session == 0) throw new IllegalArgumentException("Inactive editor");
        this.winId = winId;
        this.session = session;
        this.serial = serial;
        this.hint = hint;
        this.purpose = purpose;
        this.surrounding = surrounding == null ? null : new String(surrounding, StandardCharsets.UTF_8);
        this.cursor = utf16Offset(surrounding, cursorByte);
        this.anchor = anchorByte == cursorByte ? cursor : utf16Offset(surrounding, anchorByte);
        this.cause = cause;
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        this.logicalWidth = logicalWidth;
        this.logicalHeight = logicalHeight;
    }

    private static int utf16Offset(byte[] utf8, int byteOffset) {
        if (utf8 == null || byteOffset <= 0) return 0;
        int n = Math.min(byteOffset, utf8.length);
        while (n > 0 && n < utf8.length && (utf8[n] & 0xC0) == 0x80) n--;
        return new String(utf8, 0, n, StandardCharsets.UTF_8).length();
    }

    public boolean hasCursor() {
        return width >= 0 && height >= 0 && (width > 0 || height > 0);
    }

    @Override public String toString() {
        return "editor " + session + "/" + serial + " hint 0x" + Integer.toHexString(hint) + " purpose " + purpose
            + (surrounding == null ? " no text" : " text " + surrounding.length() + " sel " + anchor + ".." + cursor)
            + (hasCursor() ? " caret " + x + "," + y + " " + width + "x" + height : " no caret");
    }
}
