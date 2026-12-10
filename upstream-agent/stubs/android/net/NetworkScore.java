package android.net;

public class NetworkScore {
    public static final class Builder {
        public Builder() {}
        public Builder setExiting(boolean value) { return this; }
        public Builder setTransportPrimary(boolean value) { return this; }
        public NetworkScore build() { return new NetworkScore(); }
    }
}
