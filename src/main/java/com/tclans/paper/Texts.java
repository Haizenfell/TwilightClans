package com.tclans.paper;

import com.tclans.domain.TextRules;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.configuration.file.FileConfiguration;
import java.util.Map;
import java.util.regex.Pattern;

/** Only administrator-owned templates are formatted. Substituted values remain literal components. */
public final class Texts {
    private static final String NORMAL_SHIELD = "&7[&#34acc9⛨&7]";
    private static final String ERROR_SHIELD = "&7[&#f06341⛨&7]";
    private static final String OLD_NORMAL_SHIELD = "&7[&a⛨&7]";
    private static final String OLD_ERROR_SHIELD = "&7[&c⛨&7]";
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.builder().character('&').hexColors().build();
    private static final Pattern TOKEN = Pattern.compile("\\{([a-zA-Z0-9_-]+)}");
    private final FileConfiguration config;
    public Texts(FileConfiguration config) { this.config = config; }
    public boolean enabled(String key) {
        String template=config.getString("messages."+key);
        return template!=null&&!template.isBlank();
    }
    public void send(Audience recipient,String key) { send(recipient,key,Map.of()); }
    public void send(Audience recipient,String key,Map<String,Component> replacements) {
        if(enabled(key))recipient.sendMessage(message(key,replacements));
    }
    public void sendError(Audience recipient, String template, String code) {
        String reason = config.getString("messages.errors." + code);
        if (reason == null) reason = config.getString("messages.errors.OPERATION_FAILED", "The clan operation failed.");
        if (!reason.isBlank()) send(recipient, template, Map.of("reason", Component.text(reason)));
    }
    public Component message(String key) { return message(key, Map.of()); }
    public Component message(String key, Map<String, Component> replacements) {
        return enabled(key)?format(config.getString("messages."+key),replacements):Component.empty();
    }
    public Component notice(String template) { return notice(template,Map.of()); }
    /** Chat-only formatting. Inventory titles and lore continue to use the unprefixed formatter. */
    public Component notice(String template,Map<String,Component> replacements) {
        String prefix = config == null ? NORMAL_SHIELD + " &7" : config.getString("messages.prefix", NORMAL_SHIELD + " &7");
        String errorPrefix = config == null ? ERROR_SHIELD + " &7" : config.getString("messages.error-prefix", ERROR_SHIELD + " &7");
        template = updateLegacyShield(template, null);
        boolean prefixed = template.startsWith(NORMAL_SHIELD) || template.startsWith(ERROR_SHIELD)
                || !prefix.isEmpty() && template.startsWith(prefix) || !errorPrefix.isEmpty() && template.startsWith(errorPrefix);
        return format(prefixed?template:prefix+template,replacements);
    }

    /** Keep customized wording when upgrading the two original stock shields. */
    static String updateLegacyShield(String template, String bundled) {
        String previous;
        if (template.startsWith(OLD_NORMAL_SHIELD)) previous = OLD_NORMAL_SHIELD;
        else if (template.startsWith(OLD_ERROR_SHIELD)) previous = OLD_ERROR_SHIELD;
        else return template;

        boolean negative = previous.equals(OLD_ERROR_SHIELD);
        if (bundled != null && bundled.startsWith(NORMAL_SHIELD)) negative = false;
        if (bundled != null && bundled.startsWith(ERROR_SHIELD)) negative = true;
        return (negative ? ERROR_SHIELD : NORMAL_SHIELD) + template.substring(previous.length());
    }
    public Component format(String template, Map<String, Component> replacements) {
        Component result=Component.empty();StringBuilder literal=new StringBuilder();String active="";
        var style=net.kyori.adventure.text.format.Style.empty();
        for(int i=0;i<template.length();){
            char ch=template.charAt(i);
            if(ch=='{' ){
                var match=TOKEN.matcher(template).region(i,template.length());
                if(match.lookingAt()){
                    if(!literal.isEmpty()){result=result.append(Component.text(literal.toString()).style(style));literal.setLength(0);}
                    Component value=replacements.getOrDefault(match.group(1),Component.text(match.group()));
                    result=result.append(value.style(value.style().merge(style,net.kyori.adventure.text.format.Style.Merge.Strategy.IF_ABSENT_ON_TARGET)));
                    i=match.end();continue;
                }
            }
            if(ch=='&'&&i+1<template.length()){
                char next=Character.toLowerCase(template.charAt(i+1));
                if(next=='&'){literal.append('&');i+=2;continue;}
                String code=null;
                if(next=='#'&&i+8<=template.length()&&template.substring(i+2,i+8).matches("[0-9a-fA-F]{6}"))code=template.substring(i,i+8);
                else if("0123456789abcdefklmnor".indexOf(next)>=0)code="&"+next;
                if(code!=null){
                    if(!literal.isEmpty()){result=result.append(Component.text(literal.toString()).style(style));literal.setLength(0);}
                    active=code.length()>2||"0123456789abcdefr".indexOf(next)>=0?code:active+code;
                    style=LEGACY.deserialize(active+"x").style();i+=code.length();continue;
                }
            }
            literal.append(ch);i++;
        }
        if(!literal.isEmpty())result=result.append(Component.text(literal.toString()).style(style));
        return result;
    }
    public static Component tag(String raw) {
        Component result = Component.empty();
        for (TextRules.TagPart part : TextRules.parseTag(raw)) {
            var style = LEGACY.deserialize(part.format() + "x").style();
            result = result.append(Component.text(part.text()).style(style));
        }
        return result;
    }
    public static String plainTag(String raw) { return TextRules.visibleTag(raw); }
}
