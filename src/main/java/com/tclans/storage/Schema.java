package com.tclans.storage;

import javax.sql.DataSource;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;

public final class Schema {
    private static final int VERSION=2;
    private Schema(){}
    /** Initializes a fresh schema. Unsupported existing data is rejected, never altered or dropped. */
    public static void initialize(DataSource source)throws SQLException,IOException {
        try(Connection connection=source.getConnection()) {
            boolean clans=exists(connection,"tc_clans"),marker=exists(connection,"tc_schema");
            if(clans&&!marker)throw new SQLException("This database contains an older clan schema. Configure a new empty database; automatic migration is disabled.");
            if(marker)try(Statement s=connection.createStatement();ResultSet r=s.executeQuery("SELECT version FROM tc_schema WHERE id=1")){
                if(r.next()) {
                    if(r.getInt(1)!=VERSION)throw new SQLException("Unsupported clan schema version. Configure a new empty database.");
                } else if(clans)throw new SQLException("The clan schema marker is missing. Configure a new empty database.");
            }
            try(InputStream input=Schema.class.getResourceAsStream("/db/schema.sql")) {
                if(input==null)throw new IOException("Missing schema");
                String sql=new String(input.readAllBytes(),StandardCharsets.UTF_8);
                try(Statement statement=connection.createStatement()) {
                    statement.setQueryTimeout(15);
                    for(String command:sql.split(";"))if(!command.isBlank())statement.execute(command);
                }
            }
        }
    }
    private static boolean exists(Connection c,String table)throws SQLException {
        try(PreparedStatement p=c.prepareStatement("SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?")){
            p.setQueryTimeout(5);p.setString(1,table);try(ResultSet r=p.executeQuery()){return r.next();}
        }
    }
}
