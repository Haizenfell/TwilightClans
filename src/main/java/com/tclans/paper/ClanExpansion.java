package com.tclans.paper;

import com.tclans.TwilightClans;
import me.clip.placeholderapi.PlaceholderAPI;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;

/** Cache-only resolution with a recursion fence around the external Prefix fallback. */
public final class ClanExpansion extends PlaceholderExpansion {
    private final TwilightClans plugin;
    private final ThreadLocal<Boolean> resolving=ThreadLocal.withInitial(()->false);
    public ClanExpansion(TwilightClans plugin){this.plugin=plugin;}
    @Override public String getIdentifier(){return "tclans";}
    @Override public String getAuthor(){return "TwilightTime";}
    @Override public String getVersion(){return plugin.getPluginMeta().getVersion();}
    @Override public boolean persist(){return true;}
    @Override public String onRequest(OfflinePlayer player,String parameter){
        if(player==null)return parameter.equalsIgnoreCase("in_clan")?"false":"";var clan=plugin.cached(player.getUniqueId());
        if(parameter.equalsIgnoreCase("in_clan"))return Boolean.toString(clan.isPresent());
        if(parameter.equalsIgnoreCase("name")||parameter.equalsIgnoreCase("clan_name"))return clan.map(c->c.name()).orElse("");
        if(parameter.equalsIgnoreCase("xp"))return clan.map(c->c.xp().toBigInteger().toString()).orElse("0");
        boolean clanTag=parameter.equalsIgnoreCase("clan_tag");
        if(!clanTag&&!parameter.equalsIgnoreCase("tag")&&!parameter.equalsIgnoreCase("prefix"))return null;
        if(clan.isPresent())return net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection().serialize(Texts.tag(clan.get().tag()));
        if(clanTag)return "";
        if(resolving.get())return "";
        resolving.set(true);
        try{String prefix=PlaceholderAPI.setPlaceholders(player,"%prefix_prefix%");return prefix.equals("%prefix_prefix%")||prefix.contains("%tclans_tag%")?"":prefix;}
        finally{resolving.remove();}
    }
}
