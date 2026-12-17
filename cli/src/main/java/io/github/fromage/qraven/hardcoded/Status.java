package io.github.fromage.qraven.hardcoded;

/**
 * Output printed while generation runs. Generation shows its progress as a single line on stderr that is rewritten in
 * place and has no newline, so anything else printed meanwhile would end up glued to the end of it. These methods clear
 * that line first, so each message starts on a line of its own and the progress line comes back on the next update.
 */
public final class Status {

    /** Returns to the start of the line and erases it. */
    public static final String ERASE_LINE = "\r\u001b[2K";

    private static volatile boolean progressShown = true;

    private Status() {
    }

    /** With {@code -Dno-progress} the progress line is never shown, so there is nothing to erase either. */
    public static void setProgressShown(boolean shown) {
        progressShown = shown;
    }

    /** Rewrites the progress line, unless progress is turned off. */
    public static void progress(String message) {
        if (progressShown) {
            System.err.print(ERASE_LINE + "  " + message);
        }
    }

    /** Clears the progress line, unless progress is turned off. */
    public static void eraseProgress() {
        if (progressShown) {
            System.err.print(ERASE_LINE);
        }
    }

    /** An informational line, on stdout. */
    public static synchronized void line(String message) {
        eraseProgress();
        System.err.flush();
        System.out.println(message);
        System.out.flush();
    }

    /** A warning, on stderr. */
    public static synchronized void warning(String message) {
        eraseProgress();
        System.err.println(message);
        System.err.flush();
    }
}
