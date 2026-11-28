package ru.wishlist.web;

/** Stack locations and exception classes without messages that may contain secrets or SQL values. */
final class SafeDiagnostics {
    private SafeDiagnostics() {}

    static String stack(Throwable error) {
        StringBuilder result = new StringBuilder();
        int causes = 0;
        while (error != null && causes++ < 6) {
            result.append(error.getClass().getName()).append('\n');
            if (error instanceof java.sql.SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().matches("[A-Z0-9]{5}")) {
                result.append("  sql_state=").append(sql.getSQLState()).append('\n');
            }
            var frames = error.getStackTrace();
            for (int index = 0; index < Math.min(frames.length, 18); index++) {
                result.append("  at ").append(frames[index]).append('\n');
            }
            error = error.getCause();
        }
        return result.toString();
    }
}
