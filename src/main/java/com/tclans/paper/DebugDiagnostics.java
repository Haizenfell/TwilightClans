package com.tclans.paper;

import com.tclans.TwilightClans;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Operator diagnostics: bounded history, opt-in live output, no connection credentials. */
public final class DebugDiagnostics implements AutoCloseable {
    private final TwilightClans plugin;
    private final Set<UUID> viewers=ConcurrentHashMap.newKeySet();
    private final Deque<String> history=new ArrayDeque<>();
    private volatile boolean console;
    public DebugDiagnostics(TwilightClans plugin){this.plugin=plugin;console=plugin.getConfig().getBoolean("debug.enabled",false);}
    private static boolean authorized(CommandSender sender){return sender instanceof ConsoleCommandSender||sender.hasPermission("twilight.clans.admin");}
    public void command(CommandSender sender,String[] args){
        if(!authorized(sender)){plugin.texts().send(sender,"no-permission");return;}
        String action=args.length==0?"status":args[0].toLowerCase(Locale.ROOT);
        switch(action){
            case "on","off"->{boolean enabled=action.equals("on");if(sender instanceof Player player){if(enabled)viewers.add(player.getUniqueId());else viewers.remove(player.getUniqueId());}else console=enabled;line(sender,"Live diagnostics "+(enabled?"enabled":"disabled")+" for this session.");}
            case "status"->{line(sender,plugin.diagnostic());line(sender,"Live output="+(sender instanceof Player p?viewers.contains(p.getUniqueId()):console)+". Use /clan debug on|off|events.");}
            case "events"->{List<String> values; synchronized(history){values=List.copyOf(history);}values.stream().skip(Math.max(0,values.size()-20)).forEach(value->line(sender,value));if(values.isEmpty())line(sender,"No diagnostic events recorded.");}
            default->line(sender,"Usage: /clan debug on|off|status|events");
        }
    }
    public void event(String detail){
        String safe=redact(Instant.now()+" "+detail);
        synchronized(history){history.addLast(safe);while(history.size()>200)history.removeFirst();}
        if(console)plugin.getLogger().info("[debug] "+safe);
        if(!viewers.isEmpty())plugin.main(()->{for(UUID id:List.copyOf(viewers)){Player player=Bukkit.getPlayer(id);if(player==null||!authorized(player))viewers.remove(id);else line(player,safe);}});
    }
    static String redact(String text){
        String safe=text.replaceAll("(?i)(rediss?://)[^/@\\s]+@","$1***@").replaceAll("(?i)(password=|password: ?|pass=)[^&\\s]+","$1***").replace('\n',' ').replace('\r',' ');
        return safe.length()>1500?safe.substring(0,1500):safe;
    }
    private static void line(CommandSender sender,String text){sender.sendMessage(Component.text("[Clans debug] ",NamedTextColor.DARK_GRAY).append(Component.text(redact(text),NamedTextColor.GRAY)));}
    public void quit(UUID player){viewers.remove(player);}
    public void reload(boolean enabled){console=enabled;}
    @Override public void close(){console=false;viewers.clear();}
}
