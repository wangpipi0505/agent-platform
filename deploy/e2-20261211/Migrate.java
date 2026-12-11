import java.sql.DriverManager;
import java.util.Set;
import org.flywaydb.core.Flyway;

/** 只运行发布 JAR 自带的 Flyway 与迁移资源，预演期间不会启动业务调度器。 */
class Migrate {
    public static void main(String[] args) throws Exception {
        String database = args[0];
        String schema = args[1];
        if (!Set.of("ap_upgrade_trial_20261211", "ap_platform_20261211").contains(database)
                || !Set.of("app", "engine", "model", "skill", "monitor", "gateway").contains(schema)) {
            throw new IllegalArgumentException("未知副本或服务");
        }
        String url = "jdbc:postgresql://127.0.0.1:25432/" + database;
        String user = System.getenv("AGENT_DB_USER");
        String password = System.getenv("AGENT_DB_PASSWORD");
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement();
             var result = statement.executeQuery("select current_database()")) {
            if (!result.next() || !database.equals(result.getString(1))) {
                throw new IllegalStateException("数据库身份不符");
            }
        }
        var flyway = Flyway.configure().dataSource(url, user, password)
                .defaultSchema(schema).schemas(schema).locations("filesystem:BOOT-INF/classes/db/migration")
                .outOfOrder(Set.of("app", "engine").contains(schema)).cleanDisabled(true).load();
        var applied = flyway.migrate();
        flyway.validate();
        System.out.println(schema + " validated, applied=" + applied.migrationsExecuted);
    }
}
