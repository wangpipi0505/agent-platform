package cn.agentplatform.standalone;

final class InstallRejected extends IllegalArgumentException {
    private final String code;

    InstallRejected(String code, String message) {
        super(message);
        this.code = code;
    }

    String code() {
        return code;
    }
}
