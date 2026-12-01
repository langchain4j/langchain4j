package com.example.classloading;

/**
 * Not annotated itself: it inherits {@code @Experimental} from its superclass ({@code @Experimental} is
 * {@code @Inherited}), and its interface carries one too.
 */
public class Child extends AnnotatedParent implements AnnotatedInterface {}
