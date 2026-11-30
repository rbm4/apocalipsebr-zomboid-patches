package cloud.apocalipse.pz.api.peer;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Marks a public instance method with the signature void handler(LocalPlayerUpdate), run on the shared client peer worker. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface OnLocalPlayerUpdate {}
