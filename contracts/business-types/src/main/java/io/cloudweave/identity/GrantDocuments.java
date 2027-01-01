package io.cloudweave.identity;

/** Checks project-local knowledge-base/document pairs without disclosing document contents. */
public interface GrantDocuments {
    boolean available(GrantCatalog.Request request);
}
