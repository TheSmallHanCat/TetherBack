package android.net;

public class NetworkAgentConfig {
    public static final class Builder {
        public Builder() {}
        public Builder setLegacyExtraInfo(String value) { return this; }
        public Builder setLegacyType(int value) { return this; }
        public Builder setLegacyTypeName(String value) { return this; }
        public NetworkAgentConfig build() { return new NetworkAgentConfig(); }
    }
}
