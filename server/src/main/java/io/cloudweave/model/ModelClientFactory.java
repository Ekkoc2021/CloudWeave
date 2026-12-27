package io.cloudweave.model;

/** Client construction stays behind this boundary. The directory owns authorization and caching. */
public interface ModelClientFactory {
    ModelPort create(ModelProfile profile, ProviderSettings.Backend backend);
}
