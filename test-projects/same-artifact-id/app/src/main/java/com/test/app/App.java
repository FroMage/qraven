package com.test.app;

public class App {
    public static String run() {
        return com.test.one.common.Greeting.hello() + com.test.two.common.Shout.shout();
    }
}
