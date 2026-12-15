package cn.agentplatform.bundle;

public final class BundleRejectedException extends IllegalArgumentException {
    private final String code;

    BundleRejectedException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
