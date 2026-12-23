package com.test.two.common;

public class Shout {
    public static String shout() {
        return com.test.one.lib.Lib.greet().toUpperCase();
    }
}
