package io.prism.gateway.provider;

/**
 * An upstream failure, classified for the failover logic.
 *
 * <p>{@code retryable} means "worth retrying on the SAME provider" (500, 502, 504). A provider
 * that is down (503), rate-limited (429), timing out or unreachable is not retried; the
 * gateway moves to the next model in the chain instead. Messages name the provider and
 * status only, never URLs or credentials.
 */
public class UpstreamException extends RuntimeException {

    public enum Kind { HTTP, TIMEOUT, CONNECT, PROTOCOL, BUSY }

    private final String provider;
    private final Kind kind;
    private final Integer status;
    private final boolean retryable;

    public UpstreamException(String provider, Kind kind, Integer status, String message, boolean retryable) {
        super(message);
        this.provider = provider;
        this.kind = kind;
        this.status = status;
        this.retryable = retryable;
    }

    public static UpstreamException http(String provider, int status) {
        return new UpstreamException(provider, Kind.HTTP, status, provider + " returned " + status,
                status == 500 || status == 502 || status == 504);
    }

    public String provider() { return provider; }
    public Kind kind() { return kind; }
    public Integer status() { return status; }
    public boolean retryable() { return retryable; }
}
