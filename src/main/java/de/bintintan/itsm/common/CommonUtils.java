package de.bintintan.itsm.common;

public class CommonUtils {
    public static Throwable findCause(Throwable exception, Class<? extends Throwable> exceptionType) {
        Throwable current = exception;
        while (current != null) {
            if (exceptionType.isInstance(current)) {
                return current;
            }
            Throwable next = current.getCause();
            if (next == current) {
                break;
            }
            current = next;
        }
        return null;
    }
}
