package io.cloudweave.notification;

/**
 * Revalidate an event against live business state just before a webhook attempt, including retries.
 * Return false only for an obsolete route or event. Temporary failures must propagate, so the
 * worker can retry without sending an unchecked notification.
 */
@FunctionalInterface
public interface DeliveryPolicy {
    boolean current(String project, String recipient, String kind, String ref, String dedup);
}
