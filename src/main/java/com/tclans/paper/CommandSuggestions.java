package com.tclans.paper;

import com.tclans.TwilightClans;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded network suggestions refreshed on workers; TAB never waits for JDBC. */
final class CommandSuggestions {
    private record Snapshot(List<String> players,List<String> clans,long loadedAt){}
    private volatile Snapshot snapshot=new Snapshot(List.of(),List.of(),0);
    private final AtomicBoolean refreshing=new AtomicBoolean();
    private final TwilightClans plugin;
    CommandSuggestions(TwilightClans plugin){
        this.plugin=plugin;
        org.bukkit.Bukkit.getScheduler().runTaskTimer(plugin,this::refresh,20L,200L);
    }
    List<String> players(){return current().players();}
    List<String> clans(){return current().clans();}
    private Snapshot current(){
        Snapshot value=snapshot;
        return value.loadedAt()!=0&&System.nanoTime()-value.loadedAt()<30_000_000_000L
                ?value:new Snapshot(List.of(),List.of(),0);
    }
    private void refresh(){
        if(!plugin.ready()||!refreshing.compareAndSet(false,true))return;
        plugin.work().submit(()->{
            try(Connection c=plugin.service().dataSource().getConnection()){
                List<String> players=query(c,"SELECT player_name FROM tc_presence WHERE expires_at>CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED) ORDER BY player_name LIMIT 8192");
                List<String> clans=clanNames(c);
                return new Snapshot(players,clans,System.nanoTime());
            }catch(SQLException e){throw new IllegalStateException("Could not refresh command suggestions",e);}
        }).whenComplete((value,error)->{if(error==null)snapshot=value;refreshing.set(false);});
    }
    static List<String> clanNames(Connection c)throws SQLException{
        return query(c,"SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.name')) FROM tc_clans WHERE status='ACTIVE' ORDER BY name_key LIMIT 4096");
    }
    private static List<String> query(Connection c,String sql)throws SQLException{
        List<String> values=new ArrayList<>();
        try(PreparedStatement p=c.prepareStatement(sql)){
            p.setQueryTimeout(3);
            try(ResultSet r=p.executeQuery()){while(r.next())values.add(r.getString(1));}
        }
        return List.copyOf(values);
    }
}
