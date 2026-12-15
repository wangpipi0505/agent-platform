package cn.agentplatform.standalone;

final class InstallRejected extends IllegalArgumentException {
    private final String code;
    private final int upstreamStatus;

    InstallRejected(String code, String message) {
        this(code, message, 0);
    }

    InstallRejected(String code, String message, int upstreamStatus) {
        super(message);
        this.code = code;
        this.upstreamStatus = upstreamStatus;
    }

    String code() {
        return code;
    }

    int upstreamStatus() {
        return upstreamStatus;
    }
}
