package org.gtlcore.gtlcore.config;

/** The same package-private migration used when the host reads its configuration. */
public final class ConfigMigrationChecks {
    private ConfigMigrationChecks() {}

    public static String migrate(String yaml) {
        String result = ConfigCategoryMigration.migrateContent(yaml);
        if (!result.equals(ConfigCategoryMigration.migrateContent(result)))
            throw new AssertionError("Configuration migration is not idempotent");
        return result;
    }
}
