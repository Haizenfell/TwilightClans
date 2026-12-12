package com.tclans.paper;

import com.tclans.TwilightClans;
import com.tclans.domain.*;
import com.tclans.integration.*;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

public final class ClanCommands implements CommandExecutor,TabCompleter {
    private final TwilightClans plugin;
    private record Confirmation(String token,long expires,String permission,Runnable action) {}
    private record HomeTarget(UUID clanId,HuskHomesBridge.HomePosition position) {}
    // Keep the resolved target and the pre-mutation roster for messages about players who just left it.
    private record Mutation(Clan before, ClanService.Command command, ClanService.Result result) {
        String playerName(String fallback) {
            boolean invitation = command.action() == ClanService.Action.INVITE || command.action() == ClanService.Action.REVOKE;
            if (invitation && result.detail() != null && !result.detail().isBlank()) return result.detail();
            Clan.Member member = before.members().get(command.target());
            return member == null ? fallback : member.name();
        }
    }
    private record PaidMutation(Clan before, ClanService.Command command) {}
    private final Map<UUID,Confirmation> confirmations=new ConcurrentHashMap<>();
    private final CommandSuggestions suggestions;
    public ClanCommands(TwilightClans plugin){
        this.plugin=plugin;this.suggestions=new CommandSuggestions(plugin);
        // Bukkit reflects every declared listener method, including synthetic lambdas.
        // Keep optional provider types in commands out of that reflection boundary.
        Bukkit.getPluginManager().registerEvents(new org.bukkit.event.Listener(){
            @org.bukkit.event.EventHandler public void quit(org.bukkit.event.player.PlayerQuitEvent event){
                confirmations.remove(event.getPlayer().getUniqueId());
            }
        },plugin);
        Bukkit.getScheduler().runTaskTimer(plugin,()->confirmations.entrySet().removeIf(e->System.nanoTime()>e.getValue().expires),600L,600L);
    }
    @Override public boolean onCommand(CommandSender sender,Command cmd,String alias,String[] args){
        if(args.length>0&&args[0].equalsIgnoreCase("open")){openRoster(sender,args);return true;}
        if(args.length>0&&args[0].equalsIgnoreCase("reload")){plugin.reload(sender);return true;}
        if(args.length>0 && args[0].equalsIgnoreCase("admin")){admin(sender,args);return true;}
        if(args.length>0 && args[0].equalsIgnoreCase("debug")){
            if(canAdmin(sender))plugin.debug(sender,Arrays.copyOfRange(args,1,args.length));
            else plugin.texts().send(sender,"no-permission");
            return true;
        }
        if(!sender.hasPermission("twilight.clans.use")){plugin.texts().send(sender,"no-permission");return true;}
        if(!(sender instanceof Player p)){plugin.texts().send(sender,"player-only");return true;}
        UUID actor=p.getUniqueId();
        if(plugin.reloading()){plugin.send(actor,"loading");return true;}
        if(args.length==0){plugin.menus().open(p,"main",0);return true;}
        String sub=CommandPermissions.canonical(args[0]);
        if(sub.equals("help")){help(p);return true;}
        if(!plugin.ready()){plugin.send(actor,"loading");return true;}
        try {
            if(!p.hasPermission(CommandPermissions.required(args)))throw new ClanException("NO_PERMISSION");
            switch(sub){
                case "cancel" -> {
                    Confirmation current=confirmations.get(actor);
                    if(current==null||args.length>1&&!current.token.equals(args[1])||!confirmations.remove(actor,current))throw new ClanException("CONFIRMATION_EXPIRED");
                    plugin.send(actor,"confirmation-cancelled");
                }
                case "confirm" -> {require(args,2);Confirmation c=confirmations.remove(actor);if(c==null||!c.token.equals(args[1])||System.nanoTime()>c.expires)throw new ClanException("CONFIRMATION_EXPIRED");if(!p.hasPermission(c.permission))throw new ClanException("NO_PERMISSION");c.action.run();}
                case "create" -> {
                    require(args,3);String name=args[1],tag=rest(args,2),actorName=p.getName();
                    TextRules.name(name,plugin.service().settings().nameLength());TextRules.tag(tag,plugin.service().settings().tagLength());
                    UUID operation=UUID.randomUUID();int cost=plugin.service().settings().creationCost();
                    plugin.paidAction(actor,cost,()->plugin.service().createClan(operation,actor,actorName,name,tag),
                            result->{plugin.changed(result.clan());plugin.send(actor,"created",Map.of("clan",Component.text(result.clan().name()),"cost",Component.text(cost)));});
                }
                case "invite", "kick", "revoke" -> {
                    require(args,2);
                    String target = args[1];
                    ClanService.Action action = ClanService.Action.valueOf(sub.toUpperCase(Locale.ROOT));
                    String message = switch (action) {
                        case INVITE -> "invite-sent";
                        case REVOKE -> "invite-revoked";
                        default -> "member-kicked";
                    };
                    mutate(actor, c -> command(actor,c,action,player(c,target),null,null),
                            change -> report(actor,change.result(),message,Map.of("player",Component.text(change.playerName(target)))));
                }
                case "accept", "decline" -> {
                    String target = args.length > 1 ? args[1] : null;
                    boolean accepting = sub.equals("accept");
                    plugin.action(actor, () -> {
                        UUID clanId;
                        if (target == null) {
                            List<UUID> invitations = plugin.service().invitations(actor);
                            if (invitations.isEmpty()) throw new ClanException("NO_INVITATIONS");
                            if (invitations.size() > 1) throw new ClanException("SPECIFY_INVITATION");
                            clanId = invitations.getFirst();
                        } else clanId = clan(target).id();
                        return plugin.service().mutate(new ClanService.Command(UUID.randomUUID(),actor,clanId,
                                accepting ? ClanService.Action.ACCEPT : ClanService.Action.DECLINE,null,null,null,false));
                    }, result -> report(actor,result,accepting ? "invite-accepted" : "invite-declined",Map.of()));
                }
                case "members","permissions","roles","top" -> plugin.menus().open(p,sub,page(args,1));
                case "leave" -> mutate(actor,c->command(actor,c,ClanService.Action.LEAVE,null,null,null),
                        change -> report(actor,change.result(),"clan-left",Map.of()));
                case "disband" -> plugin.action(actor,()->{
                    Clan clan=own(actor);if(!clan.owner().equals(actor))throw new ClanException("NO_PERMISSION");return clan;
                },clan->confirmDisband(p,clan));
                case "transferowner" -> {require(args,2);String who=args[1];mutate(actor,c->command(actor,c,ClanService.Action.TRANSFER_OWNER,player(c,who),null,null),
                            change -> report(actor,change.result(),"ownership-transferred",Map.of("player",Component.text(change.playerName(who)))));}
                case "rename" -> {require(args,2);String value=rest(args,1);TextRules.name(value,plugin.service().settings().nameLength());
                    mutate(actor,c->command(actor,c,ClanService.Action.RENAME,null,value,null),
                            change -> report(actor,change.result(),"clan-renamed",Map.of()));}
                case "tag" -> {require(args,2);String value=rest(args,1);TextRules.tag(value,plugin.service().settings().tagLength());
                    paidMutate(actor,plugin.service().settings().tagCost(),c->{if(!c.owner().equals(actor))throw new ClanException("OWNER_ONLY");return command(actor,c,ClanService.Action.TAG,null,value,null);});}
                case "pvp" -> {
                    Consumer<Clan> refresh = plugin.menus().friendlyFireRefresh(p);
                    mutate(actor,c->command(actor,c,ClanService.Action.TOGGLE_PVP,null,null,null), change -> {
                        Clan clan = change.result().clan();
                        if (change.result().code().equals("PVP_TOGGLE_COOLDOWN")) {
                            long seconds = Long.parseLong(change.result().detail());
                            plugin.send(actor,"pvp-cooldown",Map.of("clan",Component.text(clan.name()),
                                    "seconds",Component.text(seconds),"time",Component.text(Clan.formatCooldown(seconds))));
                            refresh.accept(clan);
                            return;
                        }
                        plugin.changed(clan);
                        String directNotice = change.result().detail();
                        if (!directNotice.isEmpty()) {
                            Component actorName = Component.text(clan.members().get(actor).name());
                            plugin.send(actor,directNotice,Map.of("clan",Component.text(clan.name()),"actor",actorName,"player",actorName));
                        }
                        refresh.accept(clan);
                    });
                }
                case "role" -> role(p,args);
                case "home" -> home(p,args);
                case "claim" -> claim(p,args);
                default -> help(p);
            }
        }catch(RuntimeException e){plugin.failure(actor,e);}
        return true;
    }
    private void role(Player p,String[] args){
        if(args.length==1){plugin.menus().open(p,"roles",0);return;}UUID actor=p.getUniqueId();String sub=args[1].toLowerCase(Locale.ROOT);
        if (sub.equals("set")) {
            require(args,4);
            mutate(actor,c->command(actor,c,ClanService.Action.SET_ROLE,player(c,args[2]),args[3],null), change ->
                    report(actor,change.result(),"role-assigned",Map.of("player",Component.text(change.playerName(args[2])),
                            "role",Component.text(args[3]))));
            return;
        }
        if (sub.equals("delete")) {
            require(args,3);
            mutate(actor,c->command(actor,c,ClanService.Action.DELETE_ROLE,null,args[2],null),
                    change -> report(actor,change.result(),"role-deleted",Map.of("role",Component.text(args[2]))));
            return;
        }
        if (sub.equals("create")) {
            require(args,5);
            Clan.Role proposed = new Clan.Role(args[2],rest(args,4),Integer.parseInt(args[3]),Set.of(),false);
            mutate(actor,c->command(actor,c,ClanService.Action.PUT_ROLE,null,plugin.json.toJson(proposed),null), change -> {
                Clan.Role saved = change.result().clan().roles().get(proposed.id());
                report(actor,change.result(),"role-saved",roleVars(saved));
            });
            return;
        }
        require(args,4);String roleId=args[2];
        mutate(actor,c->{
            Clan.Role old=Optional.ofNullable(c.roles().get(roleId)).orElseThrow(()->new ClanException("ROLE_NOT_FOUND"));
            if (old.owner() && Set.of("grant","revoke","priority").contains(sub)) throw new ClanException("OWNER_PROTECTED");
            Set<ClanPermission> perms=old.permissions().isEmpty()?EnumSet.noneOf(ClanPermission.class):EnumSet.copyOf(old.permissions());
            String name=old.name();int priority=old.priority();
            switch(sub){
                case "grant" -> perms.add(ClanPermission.valueOf(args[3].toUpperCase(Locale.ROOT)));
                case "revoke" -> perms.remove(ClanPermission.valueOf(args[3].toUpperCase(Locale.ROOT)));
                case "rename" -> name=rest(args,3);
                case "priority" -> priority=Integer.parseInt(args[3]);
                default -> throw new ClanException("USAGE");
            }
            return command(actor,c,ClanService.Action.PUT_ROLE,null,plugin.json.toJson(new Clan.Role(roleId,name,priority,perms,old.owner())),null);
        },change -> {
            Clan.Role saved = change.result().clan().roles().get(roleId);
            Map<String,Component> vars = roleVars(saved);
            String message = switch (sub) {
                case "grant", "revoke" -> {
                    vars.put("permission",Component.text(args[3].toUpperCase(Locale.ROOT)));
                    yield sub.equals("grant") ? "role-permission-granted" : "role-permission-revoked";
                }
                case "rename" -> "role-renamed";
                case "priority" -> "role-priority-set";
                default -> throw new IllegalStateException("Unknown role action " + sub);
            };
            report(actor,change.result(),message,vars);
        });
    }
    private static Map<String,Component> roleVars(Clan.Role role) {
        return new HashMap<>(Map.of("role",Component.text(role.id()), "name",Component.text(role.name()),
                "priority",Component.text(role.priority())));
    }
    private void home(Player p,String[] args){
        UUID actor=p.getUniqueId();String sub=args.length>1?args[1].toLowerCase(Locale.ROOT):"go";
        if(sub.equals("status")){
            plugin.action(actor,()->own(actor).integrations().containsKey("home.position"),
                    set->plugin.send(actor,set?"home-status-set":"home-status-unset"));return;
        }
        if(sub.equals("delete")){
            plugin.action(actor, () -> {
                Clan clan = own(actor);
                if (!clan.permits(actor,ClanPermission.SET_HOME)) throw new ClanException("NO_PERMISSION");
                if (!clan.integrations().containsKey("home.position")) throw new ClanException("HOME_NOT_SET");
                Map<String,String> changes = new HashMap<>();
                changes.put("home.position",null);
                changes.put("home.node",null);
                return plugin.service().putIntegrations(UUID.randomUUID(),actor,clan.id(),clan.version(),changes);
            }, result -> report(actor,result,"home-deleted",Map.of()));
            return;
        }
        if(plugin.homes()==null)throw new ClanException("INTEGRATION_UNAVAILABLE");
        if(sub.equals("set")){
            plugin.homes().capture(actor).whenComplete((pos,error)->{
                if(error!=null){plugin.failure(actor,error);return;}
                try{
                    if(plugin.regions()==null)throw new ClanException("INTEGRATION_UNAVAILABLE");
                    plugin.regions().validateHomePlacement(actor,pos);
                }catch(RuntimeException denied){plugin.failure(actor,denied);return;}
                plugin.action(actor,()->{Clan c=own(actor);return plugin.service().putIntegrations(UUID.randomUUID(),actor,c.id(),c.version(),Map.of("home.position",plugin.json.toJson(pos),"home.node",plugin.nodeId()));},result -> report(actor,result,"home-set",Map.of()));
            });return;
        }
        if(!sub.equals("go"))throw new ClanException("USAGE");
        plugin.requireTeleportAllowed(actor);
        plugin.action(actor,()->{Clan c=own(actor);String value=c.integrations().get("home.position");if(value==null)throw new ClanException("HOME_NOT_SET");return new HomeTarget(c.id(),plugin.json.fromJson(value,HuskHomesBridge.HomePosition.class));},
                target->plugin.homes().requestTeleport(actor,target.clanId(),target.position()).whenComplete((result,error)->{
                    if(error!=null)plugin.failure(actor,error);
                    else switch (result.status()) {
                        case STARTED -> plugin.send(actor,"teleport-started");
                        case REJECTED -> plugin.send(actor,"teleport-rejected");
                        case UNAVAILABLE -> plugin.send(actor,"integration-unavailable");
                        case REPORTED_BY_PROVIDER -> { /* HuskHomes has already sent its specific reason. */ }
                    }
                }));
    }
    private void claim(Player p,String[] args){
        UUID actor=p.getUniqueId();String sub=args.length>1?args[1].toLowerCase(Locale.ROOT):"info";
        if(sub.equals("info")){plugin.menus().open(p,"main",0);return;}
        if(sub.equals("buy")){
            BigDecimal count=args.length>2?amount(args[2]):BigDecimal.ONE;int cost;
            try{cost=Math.multiplyExact(count.intValueExact(),plugin.service().settings().areaPrice());}
            catch(ArithmeticException invalid){throw new ClanException("INVALID_AMOUNT");}
            paidMutate(actor,cost,c->command(actor,c,ClanService.Action.BUY_AREA,null,null,count));return;
        }
        if(plugin.regions()==null)throw new ClanException("INTEGRATION_UNAVAILABLE");
        switch(sub){
            case "create"->{int configured=plugin.getConfig().getInt("integrations.claims.default-radius",0);Integer radius=args.length>2?Integer.valueOf(args[2]):configured>0?configured:null;plugin.regions().create(p,radius);}
            case "delete"->plugin.regions().delete(p);
            case "show"->plugin.regions().show(p);
            default->throw new ClanException("USAGE");
        }
    }
    private void admin(CommandSender sender,String[] args){
        if(!canAdmin(sender)){plugin.texts().send(sender,"no-permission");return;}
        if(!plugin.ready()){plugin.texts().send(sender,"loading");return;}
        if(plugin.reloading()){plugin.texts().send(sender,"loading");return;}
        try{
            require(args,2);
            if(args[1].equalsIgnoreCase("status")){plugin.texts().send(sender,"admin-result",Map.of("result",Component.text(plugin.diagnostic())));return;}
            require(args,3);String sub=args[1].toLowerCase(Locale.ROOT);String value=args.length>3?rest(args,3):null;
            ClanService.Action action=switch(sub){case"rename"->ClanService.Action.ADMIN_RENAME;case"tag"->ClanService.Action.ADMIN_TAG;case"delete"->ClanService.Action.ADMIN_DELETE;default->throw new ClanException("USAGE");};
            if(action!=ClanService.Action.ADMIN_DELETE&&value==null)throw new ClanException("USAGE");
            UUID actor=sender instanceof Player p?p.getUniqueId():new UUID(0,0);
            if(action==ClanService.Action.ADMIN_DELETE&&(args.length<4||!args[3].equals("CONFIRM"))){
                plugin.texts().send(sender,"admin-delete-confirmation",Map.of("command",Component.text("/clan admin delete "+args[2]+" CONFIRM")));return;
            }
            plugin.work().submit(() -> plugin.service().mutate(new ClanService.Command(
                    UUID.randomUUID(),actor,clan(args[2]).id(),action,null,value,null,true))
            ).whenComplete((result,error)->plugin.main(()->{
                if (error != null) {
                    plugin.texts().sendError(sender,"admin-error",TwilightClans.failureCode(error));
                    return;
                }
                Clan clan = result.clan();
                plugin.changed(clan);
                switch (action) {
                    case ADMIN_RENAME -> plugin.texts().send(sender,"admin-clan-renamed",Map.of("clan",Component.text(clan.name())));
                    case ADMIN_TAG -> plugin.texts().send(sender,"admin-tag-changed",Map.of("clan",Component.text(clan.name()),"tag",Texts.tag(clan.tag())));
                    case ADMIN_DELETE -> plugin.texts().send(sender,"admin-clan-disbanded",Map.of("clan",Component.text(clan.name())));
                    default -> throw new IllegalStateException("Unknown admin action " + action);
                }
            }));
        }catch(RuntimeException error){plugin.texts().send(sender,"admin-help");}
    }
    private void openRoster(CommandSender sender,String[] args){
        if(!canAdmin(sender)){plugin.texts().send(sender,"no-permission");return;}
        if(!plugin.acceptingActions()){plugin.texts().send(sender,"loading");return;}
        if(args.length!=3){plugin.texts().send(sender,"admin-open-usage");return;}
        Player target=Bukkit.getPlayerExact(args[1]);
        if(target==null||!target.isOnline()){
            plugin.texts().send(sender,"admin-open-target-offline",Map.of("player",Component.text(args[1])));return;
        }
        plugin.menus().openRoster(target,args[2],
                ()->canAdmin(sender)&&(!(sender instanceof Player admin)||admin.isOnline()&&Bukkit.getPlayer(admin.getUniqueId())==admin)
                        &&target.isOnline()&&Bukkit.getPlayer(target.getUniqueId())==target,
                clan->plugin.texts().send(sender,"admin-open-success",Map.of("player",Component.text(target.getName()),"clan",Component.text(clan.name()))),
                failure->plugin.texts().sendError(sender,"admin-error",TwilightClans.failureCode(failure)));
    }
    static boolean canAdmin(CommandSender sender){
        return sender instanceof ConsoleCommandSender||sender.hasPermission("twilight.clans.admin");
    }
    public void clearConfirmations(){confirmations.clear();}
    private void mutate(UUID actor, Function<Clan,ClanService.Command> build, Consumer<Mutation> success) {
        plugin.action(actor, () -> {
            Clan before = own(actor);
            ClanService.Command command = build.apply(before);
            return new Mutation(before,command,plugin.service().mutate(command));
        }, success);
    }
    private void report(UUID actor, ClanService.Result result, String message, Map<String,Component> fields) {
        plugin.changed(result.clan());
        Map<String,Component> vars = new HashMap<>(fields);
        vars.put("clan",Component.text(result.clan().name()));
        plugin.send(actor,message,vars);
    }
    private void paidMutate(UUID actor, int cost, Function<Clan,ClanService.Command> build) {
        plugin.action(actor, () -> {
            Clan before = own(actor);
            return new PaidMutation(before,build.apply(before));
        }, prepared -> {
            ClanService.Command command = prepared.command();
            Clan before = prepared.before();
            if (command.action() == ClanService.Action.TAG && Objects.equals(command.value(),before.tag())) {
                plugin.send(actor,"tag-unchanged",Map.of("clan",Component.text(before.name()),"tag",Texts.tag(before.tag())));
                return;
            }
            plugin.paidAction(actor,cost,() -> plugin.service().mutate(command), result -> {
                if (command.action() == ClanService.Action.TAG) {
                    report(actor,result,"tag-changed",Map.of("tag",Texts.tag(result.clan().tag()),"cost",Component.text(cost)));
                } else {
                    long area = Math.multiplyExact(command.amount().longValueExact(),plugin.service().settings().areaIncrement());
                    report(actor,result,"area-purchased",Map.of("count",Component.text(command.amount().toPlainString()),
                            "area",Component.text(area),"limit",Component.text(result.clan().areaLimit()),"cost",Component.text(cost)));
                }
            });
        });
    }
    private ClanService.Command command(UUID actor,Clan c,ClanService.Action action,UUID target,String value,BigDecimal amount){return new ClanService.Command(UUID.randomUUID(),actor,c.id(),action,target,value,amount,false);}
    private Clan own(UUID actor){return plugin.service().findPlayerClan(actor).filter(c->c.status()==Clan.Status.ACTIVE).orElseThrow(()->new ClanException("NOT_MEMBER"));}
    private Clan clan(String value){try{return plugin.service().findClan(UUID.fromString(value)).orElseThrow(()->new ClanException("NOT_FOUND"));}catch(IllegalArgumentException ignored){return plugin.service().findByName(value).orElseThrow(()->new ClanException("NOT_FOUND"));}}
    private UUID player(Clan c,String input){try{return UUID.fromString(input);}catch(IllegalArgumentException ignored){}
        return c.members().values().stream().filter(m->m.name().equalsIgnoreCase(input)).map(Clan.Member::id).findFirst().or(()->plugin.service().findPlayerUUIDByName(input)).orElseThrow(()->new ClanException("PLAYER_OFFLINE"));}
    private void confirmDisband(Player p,Clan clan){
        UUID actor=p.getUniqueId();
        Runnable action=()->mutate(actor,current->{
            if(!current.id().equals(clan.id()))throw new ClanException("CONFIRMATION_EXPIRED");
            return command(actor,current,ClanService.Action.DISBAND,null,null,null);
        }, change -> report(actor,change.result(),"clan-disbanded",Map.of()));
        Component description=plugin.texts().message("confirmation-description",Map.of("clan",Component.text(clan.name()),"description",Component.text("Permanently disband clan "+clan.name()+" and delete its claim.")));
        long seconds=plugin.getConfig().getLong("messages.confirmation-seconds",30);if(seconds<1||seconds>300)throw new IllegalArgumentException("confirmation-seconds must be1..300");
        String token=UUID.randomUUID().toString().substring(0,8);confirmations.put(p.getUniqueId(),new Confirmation(token,System.nanoTime()+seconds*1_000_000_000L,CommandPermissions.PREFIX+"disband",action));
        Component confirm=confirmationButton(plugin.texts().message("confirmation-confirm"),token,true,description);
        Component cancel=confirmationButton(plugin.texts().message("confirmation-cancel"),token,false,description);
        if(plugin.texts().enabled("confirmation-description"))p.sendMessage(description);
        plugin.send(p.getUniqueId(),"confirmation",Map.of("confirm",confirm,"cancel",cancel,"command",confirm,"seconds",Component.text(seconds)));
    }
    static Component confirmationButton(Component label,String token,boolean accept,Component description){
        Component result=label.clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/clan "+(accept?"confirm ":"cancel ")+token));
        return accept?result.hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(description)):result;
    }
    private static void require(String[] args,int count){if(args.length<count)throw new ClanException("USAGE");}
    private static String rest(String[] args,int from){return String.join(" ",Arrays.copyOfRange(args,from,args.length));}
    private static int page(String[] args,int from){return args.length>from?Math.max(0,Integer.parseInt(args[from])-1):0;}
    private static BigDecimal amount(String value){
        if(value.length()>65||!value.matches("[0-9]+"))throw new ClanException("INVALID_AMOUNT");
        BigDecimal n=new BigDecimal(value);
        if(n.signum()<=0||n.precision()>65)throw new ClanException("INVALID_AMOUNT");
        return n;
    }
    private void help(Player p){for(String line:plugin.getConfig().getStringList("messages.help"))p.sendMessage(plugin.texts().notice(line));}
    @Override public List<String> onTabComplete(CommandSender s,Command c,String alias,String[] args){
        if(args.length==0)return List.of();
        boolean use=s.hasPermission(CommandPermissions.PREFIX+"use"),admin=canAdmin(s);
        String root=CommandPermissions.canonical(args[0]);
        List<String> choices;
        if(args.length==1){
            choices=CommandPermissions.COMMANDS.stream().filter(value->value.equals("reload")?s instanceof ConsoleCommandSender||s.hasPermission("twilight.clans.reload"):administrativeRoot(value)?admin:
                    use&&s instanceof Player&&CommandPermissions.visibleRoot(value,s::hasPermission)&&roleAllows(s,value,"")).toList();
        }else if(root.equals("reload"))return List.of();
        else if(root.equals("open")){
            choices=!admin?List.of():args.length==2?Bukkit.getOnlinePlayers().stream().map(Player::getName).toList():args.length==3?suggestions.clans():List.of();
        }
        else if(root.equals("admin")){
            choices=admin?adminSuggestions(args):List.of();
        }else if(root.equals("debug")){
            choices=admin?debugSuggestions(args):List.of();
        }else if(!use||!(s instanceof Player))return List.of();
        else if(args.length==2&&!CommandPermissions.children(root).isEmpty()){
            choices=CommandPermissions.children(root).stream().filter(child->s.hasPermission(CommandPermissions.required(root,child))&&roleAllows(s,root,child)).toList();
        }else if(!s.hasPermission(CommandPermissions.required(args)))return List.of();
        else choices=argumentSuggestions((Player)s,root,args);
        String prefix=args[args.length-1].toLowerCase(Locale.ROOT);
        return choices.stream().filter(Objects::nonNull).filter(value->value.toLowerCase(Locale.ROOT).startsWith(prefix))
                .distinct().sorted(String.CASE_INSENSITIVE_ORDER).limit(100).toList();
    }
    static boolean administrativeRoot(String root){return root.equals("admin")||root.equals("debug")||root.equals("open");}
    private List<String> debugSuggestions(String[] args){
        if(args.length==2)return CommandPermissions.children("debug");
        return List.of();
    }
    private List<String> adminSuggestions(String[] args){
        if(args.length==2)return CommandPermissions.children("admin");
        String child=args[1].toLowerCase(Locale.ROOT);
        if(Set.of("rename","tag","delete").contains(child)&&args.length==3)return suggestions.clans();
        if(child.equals("delete")&&args.length==4)return List.of("CONFIRM");
        return List.of();
    }
    private List<String> argumentSuggestions(Player player,String root,String[] args){
        Clan clan=plugin.cached(player.getUniqueId()).orElse(null);
        if(args.length==2){
            return switch(root){
                case "invite","revoke"->suggestions.players().stream().filter(name->!name.equalsIgnoreCase(player.getName()))
                        .filter(name->clan==null||clan.members().values().stream().noneMatch(member->member.name().equalsIgnoreCase(name))).toList();
                case "kick","transferowner"->memberSuggestions(clan,player.getUniqueId(),true);
                case "accept","decline"->suggestions.clans();
                case "members","top"->List.of("1","2","3","4","5");
                default->List.of();
            };
        }
        String child=args[1].toLowerCase(Locale.ROOT);
        if(root.equals("role")&&clan!=null){
            if(args.length==3){
                if(child.equals("set"))return memberSuggestions(clan,player.getUniqueId(),false);
                if(Set.of("delete","grant","revoke","rename","priority").contains(child))return roleSuggestions(clan,player.getUniqueId(),false);
            }
            if(args.length==4){
                if(child.equals("set"))return roleSuggestions(clan,player.getUniqueId(),true);
                if(child.equals("grant")||child.equals("revoke"))return Arrays.stream(ClanPermission.values()).map(Enum::name).toList();
                if(child.equals("create")||child.equals("priority"))return List.of("0","10","50","100");
            }
        }
        if(root.equals("claim")&&args.length==3){
            if(child.equals("buy"))return List.of("1","2","5","10");
            if(child.equals("create"))return List.of("5","10","15","20","25","30");
        }
        return List.of();
    }
    private List<String> memberSuggestions(Clan clan,UUID actor,boolean excludeActor){
        if(clan==null)return List.of();
        int priority=Optional.ofNullable(clan.members().get(actor)).map(member->clan.roles().get(member.role())).map(Clan.Role::priority).orElse(Integer.MIN_VALUE);
        return clan.members().values().stream().filter(member->!member.id().equals(clan.owner()))
                .filter(member->!excludeActor||!member.id().equals(actor))
                .filter(member->actor.equals(clan.owner())||Optional.ofNullable(clan.roles().get(member.role())).map(role->role.priority()<priority).orElse(false))
                .map(Clan.Member::name).toList();
    }
    private List<String> roleSuggestions(Clan clan,UUID actor,boolean assign){
        int priority=Optional.ofNullable(clan.members().get(actor)).map(member->clan.roles().get(member.role())).map(Clan.Role::priority).orElse(Integer.MIN_VALUE);
        return clan.roles().values().stream().filter(role->!assign||!role.owner())
                .filter(role->!assign||actor.equals(clan.owner())||role.priority()<priority).map(Clan.Role::id).toList();
    }
    /** Suggestions can use cached roles; every write is still rechecked in MariaDB. */
    private boolean roleAllows(CommandSender sender,String root,String child){
        if(!(sender instanceof Player player))return root.equals("admin");
        if(root.equals("confirm"))return false; // Confirmation tokens stay in click events, never TAB text.
        if(root.equals("cancel")){Confirmation current=confirmations.get(player.getUniqueId());return current!=null&&System.nanoTime()<current.expires;}
        if(Set.of("help","top").contains(root)||root.equals("home")&&child.equals("status"))return true;
        Clan clan=plugin.cached(player.getUniqueId()).orElse(null);
        if(Set.of("create","accept","decline").contains(root))return clan==null;
        if(clan==null)return false;
        UUID actor=player.getUniqueId();
        return switch(root){
            case "invite","revoke"->clan.permits(actor,ClanPermission.INVITE);
            case "kick"->clan.permits(actor,ClanPermission.KICK);
            case "transferowner","disband"->clan.owner().equals(actor);
            case "rename"->clan.permits(actor,ClanPermission.RENAME);
            case "tag"->clan.owner().equals(actor);
            case "pvp"->clan.permits(actor,ClanPermission.TOGGLE_PVP);
            case "role"->child.isEmpty()||(child.equals("set")?clan.permits(actor,ClanPermission.ASSIGN_ROLE):clan.owner().equals(actor));
            case "home"->!Set.of("set","delete").contains(child)||clan.permits(actor,ClanPermission.SET_HOME);
            case "claim"->switch(child){case "buy"->true;case "create","delete"->clan.permits(actor,ClanPermission.MANAGE_CLAIM);default->true;};
            default->true;
        };
    }
}
