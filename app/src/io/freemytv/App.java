package io.freemytv;

import android.app.Application;
import android.content.Context;

/** Gives Prefs a context in every process. */
public class App extends Application {
    private static App app;

    /** The application, for code with no context of its own (the keys your own servers take, Secrets). */
    static Context context() {
        return app;
    }

    @Override public void onCreate() {
        super.onCreate();
        app = this;
        Prefs.init(this);
        Place.init(this);
    }
}
