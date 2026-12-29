package dev.aiphonecaller;

import android.content.Context;

/** The companies whose AI can talk in a call. The user chooses one, and a call stays to its end with the one that it has begun with. */
enum AiService {
    OPENAI("openai", "OpenAI", 30, "vault", "openai-key"),
    GOOGLE("google", "Google", 55, "vault-google", "google-key");

    /** As the core calls it, see service.rs. Also in what is stored. */
    final String id;
    final String title;
    /** How long it may keep what was said, in order to find abuse. From the pages of both, 2026-12-28. */
    final int keepsDays;
    /** Where its key is kept. Those of OpenAI have to stay as they are, or the stored key would be lost. */
    final String file;
    final String alias;

    AiService(String id, String title, int keepsDays, String file, String alias) {
        this.id = id;
        this.title = title;
        this.keepsDays = keepsDays;
        this.file = file;
        this.alias = alias;
    }

    static AiService chosen(Context context) {
        return named(Preferences.service(context));
    }

    /** Until 0.42 there was only OpenAI. */
    static AiService named(String id) {
        return GOOGLE.id.equals(id) ? GOOGLE : OPENAI;
    }

    KeyVault vault(Context context) {
        return new KeyVault(context, this);
    }
}
