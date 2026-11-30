package cloud.apocalipse.pz.api.peer;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Marks a public instance method with the signature void handler(PeerMessage). */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface OnPeerMessage {
    String command();
    DeliveryThread thread() default DeliveryThread.WORKER;
    /** Allows distinct binary messages within the recent replay window to arrive out of order. */
    boolean allowReordering() default false;
}
