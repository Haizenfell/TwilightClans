package com.tclans.paper;

import com.tclans.TwilightClans;
import com.tclans.domain.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitTask;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Presentation only: every resource change is authorized again by commands and the JDBC service. */
public final class ClanMenus implements Listener, AutoCloseable {
    private static final List<String> LIST_SCREENS=List.of("members","assign","roles","permissions","role","top","roster");
    private static final List<String> PODIUM_STYLES=List.of("first","second","third");
    private static final Set<String> ALL_SCREENS=Set.of("main","guest","members","assign","roles","permissions","role","top","roster");
    private static final Set<String> CLAN_COMMANDS=Set.of("clan","clans","tclans","twilightclans:clan","twilightclans:clans","twilightclans:tclans");
    private static final String PVP_COOLDOWN="pvp-cooldown";
    private static final Set<String> MEMBER_ICONS=Set.of("menu-styles.members.member.material","menu-styles.assign.member.material","menu-styles.roster.member.material");
    private static final PlainTextComponentSerializer PLAIN=PlainTextComponentSerializer.plainText();
    private static final Pattern TOKEN=Pattern.compile("\\{([a-zA-Z0-9_-]+)}");
    private final TwilightClans plugin;
    private final YamlConfiguration config;
    private final DateTimeFormatter dates;
    private final List<String> disabledLore;
    private final TextColor disabledColor;
    private ChatPrompts prompts;
    private boolean closed;
    private final Map<UUID,UUID> rosterRequests=new HashMap<>();
    private final Map<String,List<Integer>> positions=new HashMap<>();
    private final Map<String,MenuMaterial.Spec> itemTypes=new HashMap<>();
    private final Map<String,ItemFlag[]> itemFlags=new HashMap<>();
    private final Map<String,String> customModels=new HashMap<>();
    private final Set<String> timedItems=new HashSet<>(),automaticCooldownLore=new HashSet<>();
    private final Map<UUID,Menu> animatedMenus=new HashMap<>();
    private final Map<UUID,Clan> animationClans=new HashMap<>();
    private final Set<UUID> missingClans=new HashSet<>();
    private final Map<UUID,UUID> clanRefreshes=new HashMap<>();
    private final Map<UUID,Long> clanRefreshTimes=new HashMap<>();
    private MenuHeads heads;
    private BukkitTask animationTask;
    private record Icon(String path,Map<String,Component> vars,boolean disabled,String override,Component title){
        private Icon(String path,Map<String,Component> vars,boolean disabled,String override){this(path,vars,disabled,override,null);}
    }
    private record RosterGrant(UUID clanId){}
    private record Layout(int size,List<Integer> content,int pageSize) {}
    private static final class Menu implements InventoryHolder {
        final UUID owner;final ClanMenus renderer;final Map<Integer,Consumer<Player>> clicks=new HashMap<>();Inventory inventory;
        final Player viewer;final String screen;final Map<Integer,Icon> dynamic=new HashMap<>();final Map<UUID,Clan> sources=new HashMap<>();long frame;
        UUID mainClanId;long cooldownSeconds;
        RosterGrant rosterGrant;
        Menu(Player viewer,ClanMenus renderer,String screen){this.owner=viewer.getUniqueId();this.viewer=viewer;this.renderer=renderer;this.screen=screen;}
        @Override public Inventory getInventory(){return inventory;}
    }

    public ClanMenus(TwilightClans plugin){
        this(plugin,loadConfiguration(plugin));
        activate();
    }
    private ClanMenus(TwilightClans plugin,YamlConfiguration configuration){
        this.plugin=plugin;
        config=configuration;
        dates=DateTimeFormatter.ofPattern(config.getString("formats.date"),Locale.forLanguageTag(config.getString("formats.locale")))
                .withZone(ZoneId.of(config.getString("formats.zone")));
        disabledLore=readDisabledLore(config.get("disabled.lore"));
        disabledColor=TextColor.fromHexString(config.getString("disabled.color",""));
        if(disabledColor==null)throw invalid("disabled.color must be #RRGGBB");
        validate();
    }
    /** File I/O only; callers may load this candidate on a worker before validating on Paper. */
    public static YamlConfiguration loadConfiguration(TwilightClans plugin){
        try{return MenuFiles.load(plugin.getDataFolder().toPath(),plugin::getResource);}
        catch(IOException|org.bukkit.configuration.InvalidConfigurationException failure){throw new IllegalStateException("Cannot load menus/ configuration",failure);}
    }
    /** Builds and validates a candidate without registering events or pending chat input. */
    public static ClanMenus prepare(TwilightClans plugin){return prepare(plugin,loadConfiguration(plugin));}
    public static ClanMenus prepare(TwilightClans plugin,YamlConfiguration configuration){return new ClanMenus(plugin,configuration);}
    public void activate(){
        if(closed)throw new IllegalStateException("Menus have been closed");
        if(prompts==null){heads=new MenuHeads(plugin);prompts=new ChatPrompts(plugin);Bukkit.getPluginManager().registerEvents(this,plugin);}
    }
    private void validate(){
        for(String screen:ALL_SCREENS)if(!config.isString("titles."+screen))throw invalid("Missing title: "+screen);
        for(String path:List.of("labels.pvp-ready","pvp-cooldown-lore"))
            if(config.contains(path)&&!config.isString(path))throw invalid("Expected text at "+path);
        fixedLayout("main");fixedLayout("guest");
        for(String screen:LIST_SCREENS){
            Layout layout=layout(screen);Set<Integer> used=new HashSet<>(layout.content());
            for(String button:List.of("previous","back","next")){
                String path=navigationPath(screen,button);
                for(int slot:slots(path,layout.size()))if(!used.add(slot))throw invalid("Navigation overlaps content: "+path);
                validateStyle(path);validateAction(config.getString(path+".action",""));
            }
            if(screen.equals("role"))for(String action:List.of("rename","priority","delete")){
                String path="role-actions."+action;
                for(int slot:slots(path,layout.size()))if(!used.add(slot))throw invalid("Role action overlaps content/navigation: "+path);
                validateStyle(path);
                if(!action.equals("delete")&&!config.isString(path+".prompt"))throw invalid("Missing role prompt: "+path);
            }
            String row=switch(screen){case "members","assign","roster"->"member";case "roles"->"role";case "permissions","role"->"permission";default->screen;};
            String rowPath=stylePath(screen,row);
            validateStyle(rowPath);validateStyle(stylePath(screen,"empty"));
            if(screen.equals("top"))validatePodiumStyles(rowPath);
            if(row.equals("permission")){
                for(String state:List.of("enabled","disabled")){
                    String variant=rowPath+"."+state;
                    material(variant+"-material");
                    validateCustomModel(variant+"-material",variant+"-custom-model-data");
                }
            }
            validateItems(screen,layout.size(),used,false);
        }
        material("disabled.material");
        validateCustomModel("disabled","disabled.custom_model_data");
        for(ClanPermission permission:ClanPermission.values())if(!config.isString("permission-labels."+permission.name()))throw invalid("Missing permission label: "+permission);
    }
    private void validatePodiumStyles(String basePath){
        Map<String,Object> base=config.getConfigurationSection(basePath).getValues(false);
        for(String place:PODIUM_STYLES){
            String path=stylePath("top",place);
            if(config.contains(path)&&!config.isConfigurationSection(path))throw invalid("Expected an item style at "+path);
            base.forEach((key,value)->config.addDefault(path+"."+key,value));
            validateStyle(path);
        }
    }
    private static List<String> readDisabledLore(Object value){
        if(value instanceof String line)return List.of(line);
        if(!(value instanceof List<?> lines))throw invalid("Expected text or a list of lines at disabled.lore");
        List<String> result=new ArrayList<>(lines.size());
        for(Object entry:lines){
            if(!(entry instanceof String line))throw invalid("Expected a text line at disabled.lore");
            result.add(line);
        }
        return List.copyOf(result);
    }
    private void fixedLayout(String screen){
        int size=config.getInt(screen+".size");validateSize(size,screen);
        validateItems(screen,size,Set.of(),true);
    }
    private List<Integer> slots(String path,int size){
        return positions.computeIfAbsent(path,key->MenuSlots.parse(config.get(key+".slot"),size,key+".slot"));
    }
    private void validateItems(String screen,int size,Set<Integer> reserved,boolean required){
        String root=screen+".items";
        if(!config.contains(root)&&!required)return;
        ConfigurationSection items=config.getConfigurationSection(root);
        if(items==null)throw invalid("Missing/invalid item collection: "+root);
        Set<Integer> background=new HashSet<>(),foreground=new HashSet<>();
        for(String id:items.getKeys(false)){
            String path=root+"."+id;
            if(!config.isConfigurationSection(path))throw invalid("Invalid item: "+path);
            validateStyle(path);
            if(screen.equals("main")){
                String placeholder="{"+PVP_COOLDOWN+"}";
                boolean explicit=config.getString(path+".name").contains(placeholder)
                        ||config.getStringList(path+".lore").stream().anyMatch(line->line.contains(placeholder));
                String action=config.getString(path+".action","");
                if(explicit)timedItems.add(path);
                else if(action.startsWith("command:")&&friendlyFireCommand(action.substring(8))){
                    timedItems.add(path);
                    automaticCooldownLore.add(path);
                }
            }
            boolean filler=config.getString(path+".action","").isEmpty();
            if(screen.equals("roster")&&!filler)throw invalid("Roster items must be read-only fillers: "+path);
            for(int slot:slots(path,size)){
                if(!(filler?background:foreground).add(slot)||!filler&&reserved.contains(slot))
                    throw invalid("Overlapping item slots: "+path);
            }
            String permission=config.getString(path+".permission","");if(!permission.isEmpty())ClanPermission.valueOf(permission);
        }
    }
    private void validateStyle(String path){
        material(path+".material");
        validateCustomModel(path,path+".custom_model_data");
        String flagsPath=path+".item_flags";
        if(config.contains(flagsPath))itemFlags.put(path,parseItemFlags(config.get(flagsPath),flagsPath));
        if(!config.isString(path+".name"))throw invalid("Missing item name: "+path);
        for(String flag:List.of("hide_tooltip","visible","owner-only"))
            if(config.contains(path+"."+flag)&&!config.isBoolean(path+"."+flag))throw invalid("Expected boolean: "+path+"."+flag);
        if(config.contains(path+".action")&&!config.isString(path+".action"))throw invalid("Expected action text: "+path);
        if(config.contains(path+".admin-name")&&!config.isString(path+".admin-name"))throw invalid("Expected admin button name: "+path);
        validateAction(config.getString(path+".action",""));
    }
    private void validateCustomModel(String styleOrMaterialOverride,String path){
        Object value=config.get(path);
        if(value==null)return;
        if(!(value instanceof String model)||model.isBlank())throw invalid("Expected a nonblank string at "+path);
        // The item's custom model data is sent with Minecraft's length-limited UTF-8 string codec.
        if(model.length()>32767)throw invalid("Model string exceeds 32767 characters at "+path);
        customModels.put(styleOrMaterialOverride,model);
    }
    private static ItemFlag[] parseItemFlags(Object value,String path){
        if(!(value instanceof List<?> entries))throw invalid("Expected a list of item flags at "+path);
        EnumSet<ItemFlag> flags=EnumSet.noneOf(ItemFlag.class);
        for(Object entry:entries){
            if(!(entry instanceof String name))throw invalid("Expected an item flag name at "+path);
            try{
                flags.add(ItemFlag.valueOf(name.strip().toUpperCase(Locale.ROOT)));
            }catch(IllegalArgumentException unknown){
                throw invalid("Unknown item flag '"+name+"' at "+path);
            }
        }
        return flags.toArray(ItemFlag[]::new);
    }
    private void validateAction(String action){
        if(action.isEmpty()||action.startsWith("command:")||action.startsWith("prompt:"))return;
        if(action.startsWith("suggest:")){
            suggestedCommand(action.substring("suggest:".length()));
            return;
        }
        if(action.startsWith("view:")&&ALL_SCREENS.contains(action.substring(5)))return;
        throw invalid("Unsupported menu action: "+action);
    }
    private static String suggestedCommand(String input){
        if(input.chars().anyMatch(c->c<32||c==127||c=='\u00a7'))
            throw invalid("suggest: requires a single line of valid chat text");
        String command=input.stripLeading();
        if(!command.startsWith("/"))command="/"+command;
        if(command.length()<2||Character.isWhitespace(command.charAt(1)))
            throw invalid("suggest: requires a command name");
        return command;
    }
    private Layout layout(String screen){
        String path="screens."+screen;int size=config.getInt(path+".size",config.getInt("lists.size"));validateSize(size,path);
        List<Integer> content=config.isList(path+".content-slots")?config.getIntegerList(path+".content-slots"):config.getIntegerList("lists.content-slots");
        int pageSize=config.getInt(path+".page-size",config.getInt("lists.page-size"));
        if(content.isEmpty()||new HashSet<>(content).size()!=content.size()||content.stream().anyMatch(n->n<0||n>=size)||pageSize<1||pageSize>content.size())
            throw invalid("Invalid content slots/page-size: "+path);
        return new Layout(size,List.copyOf(content),pageSize);
    }
    private static void validateSize(int size,String path){if(size<9||size>54||size%9!=0)throw invalid("Size must be 9..54 in complete rows: "+path);}
    private static IllegalArgumentException invalid(String message){return new IllegalArgumentException("menus/: "+message);}
    private static String stylePath(String screen,String style){return "menu-styles."+screen+"."+style;}
    private static String navigationPath(String screen,String name){return "menu-navigation."+screen+"."+name;}
    private MenuMaterial.Spec material(String path){
        return itemTypes.computeIfAbsent(path,key->{
            if(!config.isString(key))throw invalid("Invalid material: "+key);
            String configured=config.getString(key);
            MenuMaterial.Spec spec=MenuMaterial.compile(configured,key);
            // Existing installations keep their menu files; their stock participant icon still needs a real skin.
            if(MEMBER_ICONS.contains(key)&&Material.matchMaterial(configured)==Material.PLAYER_HEAD)
                return new MenuMaterial.Spec(MenuMaterial.Kind.PLAYER,spec.prototype(),"{member-uuid}");
            return spec;
        });
    }

    public void open(Player player,String screen,int page){
        if(closed||plugin.menus()!=this||!plugin.acceptingActions())return;
        if(!ALL_SCREENS.contains(screen)){plugin.failure(player.getUniqueId(),new ClanException("USAGE"));return;}
        if(screen.equals("roster")){plugin.failure(player.getUniqueId(),new ClanException("TARGET_REQUIRED"));return;}
        if(!access(player,screen))return;
        if(!plugin.ready()){plugin.send(player.getUniqueId(),"loading");return;}
        if(screen.equals("top")){show(player,screen,page,null,null);return;}
        if(screen.equals("guest")){showGuest(player);return;}
        Optional<Clan> cached=plugin.cached(player.getUniqueId());
        if(cached.isPresent()){show(player,screen,page,cached.get(),null);return;}
        if(screen.equals("main")&&plugin.membershipVerified(player.getUniqueId())){showGuest(player);return;}
        plugin.refreshPlayer(player.getUniqueId()).whenComplete((clan,error)->plugin.main(()->{
            if(error!=null)plugin.failure(player.getUniqueId(),error);else if(clan.isEmpty())showGuest(player);else show(player,screen,page,clan.get(),null);
        }));
    }
    private void showGuest(Player player){
        if(closed||plugin.menus()!=this||!plugin.acceptingActions()||!player.isOnline()||!access(player,"guest"))return;Menu menu=create(player,config.getInt("guest.size"),"guest",variables(player,null));
        fixedItems(player,menu,"guest",null);openMenu(menu);
    }
    private Menu create(Player player,int size,String screen,Map<String,Component> vars){
        Menu menu=new Menu(player,this,screen);menu.inventory=Bukkit.createInventory(menu,size,menuText(plugin.texts().format(config.getString("titles."+screen),vars)));return menu;
    }
    private Menu openMainMenu(Player player){
        return player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu
                &&menu.renderer==this&&menu.viewer==player&&menu.screen.equals("main")?menu:null;
    }
    /** Capture this view before SQL runs so completing a toggle cannot reopen a closed or replaced menu. */
    Consumer<Clan> friendlyFireRefresh(Player player){
        Menu menu=openMainMenu(player);
        if(menu==null)return ignored->{};
        return committed->{
            if(closed||plugin.menus()!=this||!player.isOnline()||!player.hasPermission(CommandPermissions.PREFIX+"use")
                    ||openMainMenu(player)!=menu)return;
            if(!committed.id().equals(menu.mainClanId))return;
            Clan current=plugin.cached(menu.owner).orElse(committed);
            if(!current.id().equals(committed.id()))return;
            if(committed.version()>current.version())current=committed;
            if(current.version()<=menu.sources.get(menu.mainClanId).version()||current.status()!=Clan.Status.ACTIVE||!current.members().containsKey(menu.owner))return;
            renderMain(menu,current);
            trackAnimation(menu);
        };
    }
    private void renderMain(Menu menu,Clan clan){
        menu.mainClanId=clan.id();
        menu.sources.put(clan.id(),clan);
        menu.cooldownSeconds=clan.friendlyFireCooldownSeconds(System.currentTimeMillis());
        menu.inventory.clear();
        menu.clicks.clear();
        menu.dynamic.clear();
        fixedItems(menu.viewer,menu,"main",clan);
    }
    private void show(Player player,String screen,int requested,Clan clan,String roleId){
        if(closed||plugin.menus()!=this||!plugin.acceptingActions()||!player.isOnline()||!access(player,screen))return;
        if(!screen.equals("top")&&(clan==null||clan.status()!=Clan.Status.ACTIVE)){showGuest(player);return;}
        if(screen.equals("main")){
            Menu menu=create(player,config.getInt("main.size"),screen,variables(player,clan));renderMain(menu,clan);openMenu(menu);return;
        }
        if(screen.equals("role")&&(roleId==null||!clan.roles().containsKey(roleId))){plugin.failure(player.getUniqueId(),new ClanException("ROLE_NOT_FOUND"));return;}
        Layout layout=layout(screen);
        List<?> entries=switch(screen){
            case "members","assign"->orderedMembers(clan);
            case "roles"->clan.roles().values().stream().sorted(Comparator.comparingInt(Clan.Role::priority).reversed().thenComparing(Clan.Role::id)).toList();
            case "permissions","role"->Arrays.asList(ClanPermission.values());
            case "top"->plugin.leaderboard();
            default->List.of();
        };
        int maxPage=Math.max(0,(entries.size()-1)/layout.pageSize()),page=Math.min(Math.max(0,requested),maxPage),start=page*layout.pageSize();
        Map<String,Component> base=variables(player,clan);base.put("page",Component.text(page+1));base.put("pages",Component.text(maxPage+1));
        if(roleId!=null){base.put("role-name",Component.text(clan.roles().get(roleId).name()));base.put("role-id",Component.text(roleId));base.put("role-priority",Component.text(clan.roles().get(roleId).priority()));}
        Menu menu=create(player,layout.size(),screen,base);
        if(clan!=null)menu.sources.put(clan.id(),clan);
        for(int n=0;n<layout.pageSize()&&start+n<entries.size();n++){
            int rank=start+n+1;
            Object value=entries.get(start+n);Map<String,Component> vars=new HashMap<>(base);vars.put("rank",Component.text(rank));
            String style;boolean disabled=false;String override=null;Consumer<Player> click=null;
            if(value instanceof Clan.Member member){
                style=stylePath(screen,"member");Clan.Role role=clan.roles().get(member.role());
                vars.put("member-name",Component.text(member.name()));vars.put("member-uuid",Component.text(member.id().toString()));
                vars.put("member-role",Component.text(role.name()));vars.put("member-joined",Component.text(dates.format(Instant.ofEpochMilli(member.joinedAt()))));
                String memberStyle=style;click=p->activate(p,config.getString(memberStyle+".action",""),vars);
            }else if(value instanceof Clan.Role role){
                style=stylePath(screen,"role");vars.put("role-id",Component.text(role.id()));vars.put("role-name",Component.text(role.name()));vars.put("role-priority",Component.text(role.priority()));
                String action=config.getString(style+".action","view:role");
                click=action.equals("view:role")?p->show(p,"role",0,clan,role.id()):p->activate(p,action,vars);
            }else if(value instanceof ClanPermission permission){
                style=stylePath(screen,"permission");boolean granted=screen.equals("permissions")?clan.permits(player.getUniqueId(),permission):clan.roles().get(roleId).owner()||clan.roles().get(roleId).permissions().contains(permission);
                boolean editable=screen.equals("role")&&player.hasPermission(CommandPermissions.PREFIX+"roles.edit")&&clan.owner().equals(player.getUniqueId())&&!clan.roles().get(roleId).owner();
                vars.put("permission-id",Component.text(permission.name()));
                vars.put("permission-name",menuLabel("permission-labels."+permission.name(),permission.name()));
                vars.put("state",stateLabel(granted));
                override=style+(granted?".enabled-material":".disabled-material");disabled=screen.equals("role")&&!editable;
                if(editable)click=p->togglePermission(p,clan.id(),roleId,permission);
            }else if(value instanceof Clan ranked){
                menu.sources.put(ranked.id(),ranked);
                style=stylePath(screen,rank<=PODIUM_STYLES.size()?PODIUM_STYLES.get(rank-1):"top");
                vars.put("name",Component.text(ranked.name()));vars.put("tag",Texts.tag(ranked.tag()));vars.put("xp",Component.text(ranked.xp().toBigInteger().toString()));vars.put("clan-id",Component.text(ranked.id().toString()));
                int topPage=page;click=p->loadRoster(p,ranked.id(),0,topPage,menu);
            }else continue;
            int slot=layout.content().get(n);place(menu,slot,styled(style,vars,disabled,override));if(click!=null&&!disabled)menu.clicks.put(slot,click);
        }
        if(entries.isEmpty())place(menu,layout.content().getFirst(),styled(stylePath(screen,"empty"),base,false,null));
        int current=page;
        navigation(menu,screen,"previous",base,page>0,p->navigate(p,screen,current-1,clan,roleId));
        navigation(menu,screen,"back",base,true,p->activate(p,config.getString(navigationPath(screen,"back")+".action","view:main"),base));
        navigation(menu,screen,"next",base,page<maxPage,p->navigate(p,screen,current+1,clan,roleId));
        if(screen.equals("role"))roleActions(player,menu,clan,roleId,base);
        fixedItems(player,menu,screen,clan,base);
        openMenu(menu);
    }
    private void loadRoster(Player player,UUID clanId,int requested,int topPage,Menu source){
        RosterGrant grant=source.rosterGrant;
        if(closed||plugin.menus()!=this||!plugin.acceptingActions()||!player.isOnline()||!rosterAccess(player,clanId,grant)
                ||player.getOpenInventory().getTopInventory().getHolder()!=source)return;
        UUID request=UUID.randomUUID(),viewer=player.getUniqueId();rosterRequests.put(viewer,request);
        plugin.work().submit(()->plugin.service().findClan(clanId).filter(clan->clan.status()==Clan.Status.ACTIVE))
                .whenComplete((found,error)->plugin.main(()->{
                    if(!rosterRequests.remove(viewer,request)||closed||plugin.menus()!=this||!plugin.acceptingActions()||!player.isOnline()
                            ||player.getOpenInventory().getTopInventory().getHolder()!=source||!rosterAccess(player,clanId,grant))return;
                    if(error!=null){plugin.failure(viewer,error);return;}
                    if(found.isEmpty()){
                        plugin.failure(viewer,new ClanException("NOT_FOUND"));
                        if(grant==null)show(player,"top",topPage,null,null);else player.closeInventory();
                        return;
                    }
                    showRoster(player,found.orElseThrow(),requested,topPage,grant);
                }));
    }
    /** Only the command layer may issue this temporary, clan-scoped read-only view grant. */
    public void openRoster(Player player,String clanName,BooleanSupplier authorized,Consumer<Clan> opened,Consumer<Throwable> failure){
        if(!Bukkit.isPrimaryThread())throw new IllegalStateException("Menu opening requires the server thread");
        Objects.requireNonNull(player);Objects.requireNonNull(clanName);Objects.requireNonNull(authorized);
        Objects.requireNonNull(opened);Objects.requireNonNull(failure);
        if(closed||plugin.menus()!=this||!plugin.acceptingActions()){failure.accept(new ClanException("NOT_READY"));return;}
        if(!player.isOnline()){failure.accept(new ClanException("PLAYER_OFFLINE"));return;}
        if(!authorized.getAsBoolean()){failure.accept(new ClanException("NO_PERMISSION"));return;}
        Inventory source=player.getOpenInventory().getTopInventory();
        UUID viewer=player.getUniqueId(),request=UUID.randomUUID();rosterRequests.put(viewer,request);
        plugin.work().submit(()->{
            Optional<Clan> found;
            try{found=plugin.service().findClan(UUID.fromString(clanName));}
            catch(IllegalArgumentException notUuid){found=plugin.service().findByName(clanName);}
            return found.filter(clan->clan.status()==Clan.Status.ACTIVE);
        }).whenComplete((found,error)->plugin.main(()->{
            if(!rosterRequests.remove(viewer,request)||closed||plugin.menus()!=this||!plugin.acceptingActions())return;
            if(!player.isOnline()){failure.accept(new ClanException("PLAYER_OFFLINE"));return;}
            if(player.getOpenInventory().getTopInventory()!=source)return;
            if(!authorized.getAsBoolean()){failure.accept(new ClanException("NO_PERMISSION"));return;}
            if(error!=null){failure.accept(error);return;}
            if(found.isEmpty()){failure.accept(new ClanException("NOT_FOUND"));return;}
            Clan clan=found.orElseThrow();
            if(showRoster(player,clan,0,0,new RosterGrant(clan.id())))opened.accept(clan);
            else failure.accept(new ClanException("OPERATION_FAILED"));
        }));
    }
    private boolean rosterAccess(Player player,UUID clanId,RosterGrant grant){
        return grant==null?access(player,"top"):grant.clanId().equals(clanId);
    }
    /** Foreign clan members are presentation only: no configured member or role action is attached. */
    private void showRoster(Player player,Clan clan,int requested,int topPage){
        showRoster(player,clan,requested,topPage,null);
    }
    private boolean showRoster(Player player,Clan clan,int requested,int topPage,RosterGrant grant){
        if(closed||plugin.menus()!=this||!plugin.acceptingActions()||!player.isOnline()||!rosterAccess(player,clan.id(),grant))return false;
        Layout layout=layout("roster");
        List<Clan.Member> entries=orderedMembers(clan);
        int maxPage=Math.max(0,(entries.size()-1)/layout.pageSize()),page=Math.min(Math.max(0,requested),maxPage),start=page*layout.pageSize();
        Map<String,Component> base=variables(player,clan);base.put("page",Component.text(page+1));base.put("pages",Component.text(maxPage+1));
        Menu menu=create(player,layout.size(),"roster",base);
        menu.rosterGrant=grant;
        menu.sources.put(clan.id(),clan);
        for(int n=0;n<layout.pageSize()&&start+n<entries.size();n++){
            Clan.Member member=entries.get(start+n);Clan.Role role=clan.roles().get(member.role());Map<String,Component> vars=new HashMap<>(base);
            vars.put("rank",Component.text(start+n+1));vars.put("member-name",Component.text(member.name()));vars.put("member-uuid",Component.text(member.id().toString()));
            vars.put("member-role",Component.text(role.name()));vars.put("member-joined",Component.text(dates.format(Instant.ofEpochMilli(member.joinedAt()))));
            place(menu,layout.content().get(n),styled(stylePath("roster","member"),vars,false,null));
        }
        if(entries.isEmpty())place(menu,layout.content().getFirst(),styled(stylePath("roster","empty"),base,false,null));
        navigation(menu,"roster","previous",base,page>0,p->loadRoster(p,clan.id(),page-1,topPage,menu));
        if(grant==null)navigation(menu,"roster","back",base,true,p->show(p,"top",topPage,null,null));
        else navigation(menu,"roster","back",base,true,Player::closeInventory,
                plugin.texts().format(config.getString(navigationPath("roster","back")+".admin-name","&eClose"),base));
        navigation(menu,"roster","next",base,page<maxPage,p->loadRoster(p,clan.id(),page+1,topPage,menu));
        fixedItems(player,menu,"roster",clan,base);
        openMenu(menu);
        return player.getOpenInventory().getTopInventory().getHolder()==menu;
    }
    private void navigate(Player player,String screen,int page,Clan clan,String roleId){show(player,screen,page,clan,roleId);}
    private void togglePermission(Player player,UUID clanId,String roleId,ClanPermission permission){
        if(!editAccess(player))return;
        plugin.action(player.getUniqueId(),()->{
            Clan fresh=plugin.service().findPlayerClan(player.getUniqueId()).orElseThrow(()->new ClanException("NOT_MEMBER"));
            if(!fresh.id().equals(clanId))throw new ClanException("NOT_MEMBER");
            Clan.Role role=Optional.ofNullable(fresh.roles().get(roleId)).orElseThrow(()->new ClanException("ROLE_NOT_FOUND"));
            Set<ClanPermission> permissions=role.permissions().isEmpty()?EnumSet.noneOf(ClanPermission.class):EnumSet.copyOf(role.permissions());
            if(!permissions.remove(permission))permissions.add(permission);
            return plugin.service().mutate(new ClanService.Command(UUID.randomUUID(),player.getUniqueId(),fresh.id(),ClanService.Action.PUT_ROLE,null,
                    plugin.json.toJson(new Clan.Role(role.id(),role.name(),role.priority(),permissions,role.owner())),null,false));
        }, result -> {
            Clan clan = result.clan();
            plugin.changed(clan);
            boolean granted = clan.roles().get(roleId).permissions().contains(permission);
            plugin.texts().send(player, granted ? "role-permission-granted" : "role-permission-revoked",
                    Map.of("clan", Component.text(clan.name()), "role", Component.text(roleId),
                            "permission", Component.text(permission.name())));
            show(player, "role", 0, clan, roleId);
        });
    }
    private void roleActions(Player player,Menu menu,Clan clan,String roleId,Map<String,Component> vars){
        Clan.Role role=clan.roles().get(roleId);
        for(String action:List.of("rename","priority","delete")){
            String path="role-actions."+action;if(!config.getBoolean(path+".visible",true))continue;
            boolean allowed=player.hasPermission(CommandPermissions.PREFIX+"roles.edit")&&clan.owner().equals(player.getUniqueId())&&(action.equals("rename")||!role.owner())
                    &&(!action.equals("delete")||clan.roles().size()>2);
            Icon item=styled(path,vars,!allowed,null);
            for(int slot:slots(path,menu.inventory.getSize())){
                place(menu,slot,item);
                if(!allowed)continue;
                if(action.equals("delete"))menu.clicks.put(slot,p->editRole(p,clan.id(),roleId,action,null));
                else menu.clicks.put(slot,p->prompts.request(p,config.getString(path+".prompt"),input->editRole(p,clan.id(),roleId,action,input)));
            }
        }
    }
    private void editRole(Player player,UUID clanId,String roleId,String action,String input){
        if(!editAccess(player))return;
        plugin.action(player.getUniqueId(),()->{
            Clan fresh=plugin.service().findPlayerClan(player.getUniqueId()).orElseThrow(()->new ClanException("NOT_MEMBER"));
            if(!fresh.id().equals(clanId))throw new ClanException("NOT_MEMBER");
            Clan.Role old=Optional.ofNullable(fresh.roles().get(roleId)).orElseThrow(()->new ClanException("ROLE_NOT_FOUND"));
            if(action.equals("delete"))return plugin.service().mutate(new ClanService.Command(UUID.randomUUID(),player.getUniqueId(),clanId,
                    ClanService.Action.DELETE_ROLE,null,roleId,null,false));
            String name=action.equals("rename")?input:old.name();
            int priority=action.equals("priority")?Integer.parseInt(input.trim()):old.priority();
            Clan.Role updated=new Clan.Role(old.id(),name,priority,old.permissions(),old.owner());
            return plugin.service().mutate(new ClanService.Command(UUID.randomUUID(),player.getUniqueId(),clanId,
                    ClanService.Action.PUT_ROLE,null,plugin.json.toJson(updated),null,false));
        }, result -> {
            Clan clan = result.clan();
            plugin.changed(clan);
            if (action.equals("delete")) {
                plugin.texts().send(player, "role-deleted", Map.of("clan", Component.text(clan.name()), "role", Component.text(roleId)));
                show(player, "roles", 0, clan, null);
                return;
            }
            Clan.Role role = clan.roles().get(roleId);
            plugin.texts().send(player, action.equals("rename") ? "role-renamed" : "role-priority-set",
                    Map.of("clan", Component.text(clan.name()), "role", Component.text(roleId),
                            "name", Component.text(role.name()), "priority", Component.text(role.priority())));
            show(player, "role", 0, clan, roleId);
        });
    }
    private void fixedItems(Player player,Menu menu,String screen,Clan clan){
        fixedItems(player,menu,screen,clan,variables(player,clan));
    }
    private void fixedItems(Player player,Menu menu,String screen,Clan clan,Map<String,Component> vars){
        ConfigurationSection section=config.getConfigurationSection(screen+".items");if(section==null)return;
        // Foreground controls first, then actionless decorations only in cells still empty.
        for(boolean filler:List.of(false,true))for(String key:section.getKeys(false)){
            String path=screen+".items."+key;if(!config.getBoolean(path+".visible",true))continue;String permission=config.getString(path+".permission","");
            String action=config.getString(path+".action","");
            if(action.isEmpty()!=filler)continue;
            boolean allowed=(permission.isEmpty()||clan!=null&&clan.permits(player.getUniqueId(),ClanPermission.valueOf(permission)))
                    &&(!config.getBoolean(path+".owner-only",false)||clan!=null&&clan.owner().equals(player.getUniqueId()))
                    &&actionAccess(player,action);
            Icon item=styled(path,vars,!allowed,null);
            for(int slot:slots(path,menu.inventory.getSize())){
                if(filler&&menu.inventory.getItem(slot)!=null)continue;
                place(menu,slot,item);
                if(!filler&&allowed)menu.clicks.put(slot,p->activate(p,action,vars));
            }
        }
    }
    private void navigation(Menu menu,String screen,String name,Map<String,Component> vars,boolean enabled,Consumer<Player> action){
        navigation(menu,screen,name,vars,enabled,action,null);
    }
    private void navigation(Menu menu,String screen,String name,Map<String,Component> vars,boolean enabled,Consumer<Player> action,Component title){
        if(!enabled)return;String path=navigationPath(screen,name);Icon item=styled(path,vars,false,null);
        if(title!=null)item=new Icon(item.path(),item.vars(),item.disabled(),item.override(),title);
        for(int slot:slots(path,menu.inventory.getSize())){place(menu,slot,item);menu.clicks.put(slot,action);}
    }
    private Icon styled(String path,Map<String,Component> vars,boolean disabled,String override){
        return new Icon(path,Map.copyOf(vars),disabled,override);
    }
    private MenuMaterial.Spec type(Icon icon){return material(icon.disabled()?"disabled.material":icon.override()==null?icon.path()+".material":icon.override());}
    private void place(Menu menu,int slot,Icon icon){
        menu.inventory.setItem(slot,paint(menu,icon));
        if(type(icon).kind()!=MenuMaterial.Kind.STATIC||timedItems.contains(icon.path()))menu.dynamic.put(slot,icon);else menu.dynamic.remove(slot);
    }
    private ItemStack paint(Menu menu,Icon icon){
        String path=icon.path();Map<String,Component> vars=icon.vars();boolean disabled=icon.disabled();
        if(timedItems.contains(path)){
            vars=new HashMap<>(vars);
            vars.put(PVP_COOLDOWN,cooldownText(menu.cooldownSeconds));
        }
        Component title=icon.title()==null?plugin.texts().format(config.getString(path+".name"),vars):icon.title();
        List<Component> lore=new ArrayList<>();
        if(disabled){
            title=Component.text(PLAIN.serialize(title)).color(disabledColor);
            for(String line:disabledLore)lore.add(plugin.texts().format(line,vars).colorIfAbsent(disabledColor));
        }else{
            for(String line:config.getStringList(path+".lore"))lore.add(plugin.texts().format(line,vars));
            if(menu.cooldownSeconds>0&&automaticCooldownLore.contains(path)){
                String template=config.getString("pvp-cooldown-lore","&7Available in &e{pvp-cooldown}");
                if(!template.isEmpty())lore.add(plugin.texts().format(template,vars));
            }
        }
        ItemStack item=head(menu,icon,type(icon));
        ItemMeta meta=item.getItemMeta();meta.displayName(menuText(title));meta.lore(lore.stream().map(ClanMenus::menuText).toList());
        String model=customModels.get(disabled?"disabled":path);
        if(!disabled&&icon.override()!=null)model=customModels.getOrDefault(icon.override(),model);
        if(model!=null){
            var data=meta.getCustomModelDataComponent();
            data.setStrings(List.of(model));
            meta.setCustomModelDataComponent(data);
        }
        ItemFlag[] flags=itemFlags.get(path);
        if(flags!=null)meta.addItemFlags(flags);
        meta.setHideTooltip(config.getBoolean(path+".hide_tooltip",false));item.setItemMeta(meta);return item;
    }
    private ItemStack head(Menu menu,Icon icon,MenuMaterial.Spec spec){
        if(spec.kind()==MenuMaterial.Kind.STATIC)return spec.prototype().clone();
        if(heads==null)return spec.prototype().clone();
        if(spec.kind()==MenuMaterial.Kind.CLAN_MEMBERS){
            UUID clanId=clanId(menu,icon);Clan clan=currentClan(menu,clanId);
            if(clan==null||clan.members().isEmpty())return spec.prototype().clone();
            List<Clan.Member> members=orderedMembers(clan);
            Clan.Member member=members.get((int)(menu.frame%members.size()));return heads.head(member.id(),member.name());
        }
        if(spec.target().equals("{member-name}")||spec.target().equals("{member-uuid}")){
            try{
                UUID member=UUID.fromString(PLAIN.serialize(icon.vars().get("member-uuid")));
                Component name=icon.vars().get("member-name");
                return heads.head(member,name==null?null:PLAIN.serialize(name));
            }catch(RuntimeException absentContext){return spec.prototype().clone();}
        }
        String target=spec.target().replace("%player_name%",menu.viewer.getName()).replace("{player}",menu.viewer.getName());
        for(String key:List.of("member-name","member-uuid"))if(icon.vars().containsKey(key))target=target.replace("{"+key+"}",PLAIN.serialize(icon.vars().get(key)));
        if(target.indexOf('%')>=0&&Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")){
            try{target=me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(menu.viewer,target);}catch(RuntimeException unavailable){return spec.prototype().clone();}
        }
        if(target.equalsIgnoreCase(menu.viewer.getName()))return heads.head(menu.owner,menu.viewer.getName());
        try{return heads.head(UUID.fromString(target),null);}catch(IllegalArgumentException ignored){}
        if(!target.matches("[A-Za-z0-9_]{1,16}"))return spec.prototype().clone();
        return heads.head(null,target);
    }
    private UUID clanId(Menu menu,Icon icon){
        Component id=icon.vars().get("clan-id");
        if(id!=null)try{return UUID.fromString(PLAIN.serialize(id));}catch(IllegalArgumentException ignored){}
        return plugin.cached(menu.owner).map(Clan::id).orElse(null);
    }
    private static List<Clan.Member> orderedMembers(Clan clan){
        return clan.members().values().stream().sorted(Comparator.comparingInt((Clan.Member member)->clan.roles().get(member.role()).priority()).reversed()
                .thenComparing(Clan.Member::name).thenComparing(member->member.id().toString())).toList();
    }
    private Clan currentClan(Menu menu,UUID id){
        if(id==null||missingClans.contains(id))return null;
        Clan fresh=animationClans.get(id),seed=menu.sources.get(id);
        Clan cached=plugin.cached(menu.owner).filter(clan->clan.id().equals(id)).orElse(null);
        if(cached!=null&&(seed==null||cached.version()>seed.version()))seed=cached;
        if(seed!=null&&(fresh==null||seed.version()>fresh.version()))fresh=seed;
        return fresh!=null&&fresh.status()==Clan.Status.ACTIVE?fresh:null;
    }
    private void openMenu(Menu menu){
        animatedMenus.remove(menu.owner);
        menu.viewer.openInventory(menu.inventory);
        trackAnimation(menu);
    }
    private void trackAnimation(Menu menu){
        if(!menu.dynamic.isEmpty()&&menu.viewer.getOpenInventory().getTopInventory().getHolder()==menu)animatedMenus.put(menu.owner,menu);
        else animatedMenus.remove(menu.owner,menu);
        if(animatedMenus.isEmpty())stopAnimation();
        else if(animationTask==null)animationTask=Bukkit.getScheduler().runTaskTimer(plugin,this::animate,20L,20L);
    }
    private void stopAnimation(){if(animationTask!=null){animationTask.cancel();animationTask=null;}if(animatedMenus.isEmpty()){animationClans.clear();missingClans.clear();clanRefreshes.clear();clanRefreshTimes.clear();}}
    private boolean updateCooldown(Menu menu,Clan cached,long now){
        if(menu.mainClanId==null)return false;
        Clan displayed=menu.sources.get(menu.mainClanId);
        if(cached!=null&&cached.id().equals(menu.mainClanId)&&cached.version()>displayed.version()
                &&cached.status()==Clan.Status.ACTIVE&&cached.members().containsKey(menu.owner)
                &&menu.viewer.hasPermission(CommandPermissions.PREFIX+"use")
                &&(cached.friendlyFire()!=displayed.friendlyFire()||cached.friendlyFireCooldownUntil()!=displayed.friendlyFireCooldownUntil())){
            renderMain(menu,cached);
            trackAnimation(menu);
            return false;
        }
        long seconds=displayed.friendlyFireCooldownSeconds(now);
        boolean changed=seconds!=menu.cooldownSeconds;
        menu.cooldownSeconds=seconds;
        return changed;
    }
    private void animate(){
        if(closed||plugin.menus()!=this){animatedMenus.clear();stopAnimation();return;}
        animatedMenus.values().removeIf(menu->!menu.viewer.isOnline()||menu.viewer.getOpenInventory().getTopInventory().getHolder()!=menu);
        if(animatedMenus.isEmpty()){stopAnimation();return;}
        if(!plugin.acceptingActions())return;
        Set<UUID> needed=new HashSet<>(),local=new HashSet<>();
        long now=System.currentTimeMillis();
        for(Menu menu:List.copyOf(animatedMenus.values())){
            Clan cached=plugin.cached(menu.owner).orElse(null);
            if(cached!=null){local.add(cached.id());animationClans.merge(cached.id(),cached,(a,b)->a.version()>b.version()?a:b);}
            boolean cooldownChanged=updateCooldown(menu,cached,now);
            menu.frame=menu.frame==Long.MAX_VALUE?0:menu.frame+1;
            for(var cell:menu.dynamic.entrySet()){
                Icon icon=cell.getValue();
                MenuMaterial.Kind kind=type(icon).kind();
                if(kind==MenuMaterial.Kind.STATIC&&!cooldownChanged)continue;
                if(kind==MenuMaterial.Kind.CLAN_MEMBERS){UUID id=clanId(menu,icon);if(id!=null)needed.add(id);}
                ItemStack next=paint(menu,icon);if(!next.equals(menu.inventory.getItem(cell.getKey())))menu.inventory.setItem(cell.getKey(),next);
            }
        }
        animationClans.keySet().retainAll(needed);missingClans.retainAll(needed);clanRefreshTimes.keySet().retainAll(needed);
        // The 1 Hz frame rate must not turn thousands of local menus into thousands of SQL reads.
        List<UUID> refresh=needed.stream().filter(id->!local.contains(id)&&!clanRefreshes.containsKey(id))
                .sorted(Comparator.<UUID>comparingLong(id->clanRefreshTimes.getOrDefault(id,0L)).thenComparing(UUID::toString)).limit(16).toList();
        for(UUID id:refresh){
            UUID request=UUID.randomUUID();
            if(clanRefreshes.putIfAbsent(id,request)!=null)continue;
            clanRefreshTimes.put(id,System.nanoTime());
            plugin.work().submit(()->plugin.service().findClan(id).filter(clan->clan.status()==Clan.Status.ACTIVE))
                .whenComplete((found,error)->plugin.main(()->{
                    if(!clanRefreshes.remove(id,request)||closed||plugin.menus()!=this||animatedMenus.isEmpty()||error!=null)return;
                    if(found.isEmpty()){animationClans.remove(id);missingClans.add(id);}
                    else{missingClans.remove(id);animationClans.merge(id,found.orElseThrow(),(a,b)->a.version()>b.version()?a:b);}
                }));
        }
    }
    /** Item text otherwise inherits Minecraft's italic default, including nested clan-tag components. */
    private static Component menuText(Component text){
        return text.decoration(TextDecoration.ITALIC,false).children(text.children().stream().map(ClanMenus::menuText).toList());
    }
    private static boolean friendlyFireCommand(String command){
        String normalized=command.strip();
        if(normalized.startsWith("/"))normalized=normalized.substring(1);
        String[] words=normalized.split("\\s+");
        return words.length==2&&words[1].equalsIgnoreCase("pvp")&&CLAN_COMMANDS.contains(words[0].toLowerCase(Locale.ROOT));
    }
    private void activate(Player player,String action,Map<String,Component> vars){
        if(action.startsWith("view:")){open(player,action.substring(5),0);return;}
        if(action.startsWith("command:")){
            String command=interpolate(action.substring(8),vars).stripLeading();
            boolean stayOpen=friendlyFireCommand(command)&&openMainMenu(player)!=null;
            if(command.startsWith("/"))command=command.substring(1);
            if(stayOpen){
                player.performCommand(command.stripTrailing().replaceAll("\\s+"," "));return;
            }
            player.closeInventory();player.performCommand(command);return;
        }
        if(action.startsWith("suggest:")){
            String expanded=interpolate(action,vars);
            if(!actionAccess(player,expanded)){plugin.send(player.getUniqueId(),"no-permission");return;}
            String command=suggestedCommand(expanded.substring("suggest:".length()));
            player.closeInventory();
            Texts texts=plugin.texts();
            if(texts.enabled("menu-command-suggestion")){
                Component hint=texts.message("menu-command-suggestion",Map.of("command",Component.text(command)));
                player.sendMessage(hint.clickEvent(ClickEvent.suggestCommand(command)));
            }
            return;
        }
        if(action.startsWith("prompt:")){player.closeInventory();player.sendMessage(plugin.texts().notice(action.substring(7),vars));}
    }
    private static String interpolate(String template,Map<String,Component> vars){
        var matcher=TOKEN.matcher(template);StringBuilder result=new StringBuilder();int start=0;
        while(matcher.find()){
            result.append(template,start,matcher.start());String key=matcher.group(1);
            if(Set.of("member-uuid","role-id","clan-id","permission-id").contains(key)&&vars.containsKey(key))result.append(PLAIN.serialize(vars.get(key)));
            else result.append(matcher.group());start=matcher.end();
        }
        return result.append(template.substring(start)).toString();
    }
    private Map<String,Component> variables(Player player,Clan clan){
        Map<String,Component> result=new HashMap<>();result.put("player",Component.text(player.getName()));
        result.put("area-price",Component.text(plugin.service().settings().areaPrice()));
        result.put("area-increment",Component.text(plugin.service().settings().areaIncrement()));
        result.put("creation-cost",Component.text(plugin.service().settings().creationCost()));result.put("tag-cost",Component.text(plugin.service().settings().tagCost()));if(clan==null)return result;
        Clan.Member member=clan.members().get(player.getUniqueId());Clan.Role role=member==null?null:clan.roles().get(member.role());
        result.put("name",Component.text(clan.name()));result.put("clan-id",Component.text(clan.id().toString()));result.put("tag",Texts.tag(clan.tag()));
        result.put("xp",Component.text(clan.xp().toBigInteger().toString()));
        result.put("members",Component.text(clan.members().size()));
        result.put("role",role==null?menuLabel("labels.unknown-role","?"):Component.text(role.name()));
        result.put("area",Component.text(clan.areaLimit()));result.put("area-used",Component.text(clan.usedArea()));result.put("area-free",Component.text(clan.freeArea()));
        result.put("pvp",stateLabel(clan.friendlyFire()));
        result.put(PVP_COOLDOWN,cooldownText(clan.friendlyFireCooldownSeconds(System.currentTimeMillis())));return result;
    }
    private Component menuLabel(String path,String fallback){
        return plugin.texts().format(config.getString(path,fallback),Map.of());
    }
    private Component stateLabel(boolean enabled){
        return enabled?menuLabel("labels.enabled","Enabled"):menuLabel("labels.disabled","Disabled");
    }
    private Component cooldownText(long seconds){
        return seconds==0?menuLabel("labels.pvp-ready","Ready"):Component.text(Clan.formatCooldown(seconds));
    }
    private boolean access(Player player,String screen){
        if(player.hasPermission(CommandPermissions.PREFIX+"use")&&player.hasPermission(screenPermission(screen)))return true;
        plugin.send(player.getUniqueId(),"no-permission");return false;
    }
    private static String screenPermission(String screen){
        return switch(screen){
            case "main","guest"->CommandPermissions.PREFIX+"use";
            case "roster"->CommandPermissions.PREFIX+"top";
            case "role"->CommandPermissions.PREFIX+"roles";
            case "assign"->CommandPermissions.PREFIX+"roles.assign";
            default->CommandPermissions.required(screen);
        };
    }
    private static boolean actionAccess(Player player,String action){
        if(!player.hasPermission(CommandPermissions.PREFIX+"use"))return false;
        if(action.startsWith("view:"))return player.hasPermission(screenPermission(action.substring(5)));
        if(action.startsWith("command:")||action.startsWith("suggest:")){
            String command=action.substring(action.indexOf(':')+1).trim();if(command.startsWith("/"))command=command.substring(1);
            String[] arguments=command.split("\\s+");
            if(arguments.length>0&&CLAN_COMMANDS.contains(arguments[0].toLowerCase(Locale.ROOT)))
                return player.hasPermission(CommandPermissions.required(Arrays.copyOfRange(arguments,1,arguments.length)));
        }
        return true;
    }
    private boolean editAccess(Player player){
        if(closed||plugin.menus()!=this||!plugin.acceptingActions())return false;
        if(player.hasPermission(CommandPermissions.PREFIX+"use")&&player.hasPermission(CommandPermissions.PREFIX+"roles.edit"))return true;
        plugin.send(player.getUniqueId(),"no-permission");return false;
    }
    @EventHandler public void click(InventoryClickEvent event){
        if(!(event.getView().getTopInventory().getHolder() instanceof Menu menu))return;event.setCancelled(true);
        if(menu.renderer!=this||closed||plugin.menus()!=this||!plugin.acceptingActions())return;
        if(!(event.getWhoClicked() instanceof Player player)||!menu.owner.equals(player.getUniqueId())||event.getRawSlot()<0||event.getRawSlot()>=menu.inventory.getSize())return;
        Consumer<Player> action=menu.clicks.get(event.getRawSlot());
        if(action!=null)Bukkit.getScheduler().runTask(plugin,()->{if(!closed&&plugin.menus()==this&&plugin.acceptingActions()&&player.isOnline()&&player.getOpenInventory().getTopInventory().getHolder()==menu)try{action.accept(player);}catch(RuntimeException failure){plugin.failure(player.getUniqueId(),failure);}});
    }
    @EventHandler public void drag(InventoryDragEvent event){if(event.getView().getTopInventory().getHolder() instanceof Menu)event.setCancelled(true);}
    @EventHandler public void openInventory(InventoryOpenEvent event){rosterRequests.remove(event.getPlayer().getUniqueId());}
    @EventHandler public void closeInventory(InventoryCloseEvent event){rosterRequests.remove(event.getPlayer().getUniqueId());if(event.getInventory().getHolder() instanceof Menu menu&&menu.renderer==this){animatedMenus.remove(menu.owner,menu);if(animatedMenus.isEmpty())stopAnimation();}}
    @EventHandler public void quit(PlayerQuitEvent event){rosterRequests.remove(event.getPlayer().getUniqueId());animatedMenus.remove(event.getPlayer().getUniqueId());if(animatedMenus.isEmpty())stopAnimation();}
    @Override public void close(){
        if(closed)return;closed=true;rosterRequests.clear();HandlerList.unregisterAll(this);
        animatedMenus.clear();stopAnimation();clanRefreshes.clear();if(heads!=null)heads.close();
        if(prompts!=null)prompts.close();
        for(Player player:Bukkit.getOnlinePlayers())if(player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu&&menu.renderer==this)player.closeInventory();
    }

    /** Startup-only menu file loading; isolated from live Bukkit inventories. */
    static final class MenuFiles {
        private static final List<String> FILES=List.of("common","main","guest","members","assign","roles","permissions","role","top","roster");
        private MenuFiles(){}

        static YamlConfiguration load(Path dataFolder,Function<String,InputStream> resources)
                throws IOException,org.bukkit.configuration.InvalidConfigurationException {
            Path directory=dataFolder.resolve("menus");Files.createDirectories(directory);
            Map<String,YamlConfiguration> loaded=new LinkedHashMap<>();
            for(String name:FILES){
                byte[] bundled;
                try(InputStream input=resources.apply("menus/"+name+".yml")){
                    if(input==null)throw new IOException("Missing bundled menus/"+name+".yml");
                    bundled=input.readAllBytes();
                }
                Path target=directory.resolve(name+".yml");
                if(!Files.exists(target)){
                    writeNew(target,bundled);
                }
                YamlConfiguration actual=parse(Files.readAllBytes(target));
                // Defaults never overwrite an administrator's existing item list.
                YamlConfiguration fallback=parse(bundled);
                // Podium overrides come from the installed file. Missing fields inherit its styles.top.
                if(name.equals("top"))for(String place:PODIUM_STYLES)fallback.set("styles."+place,null);
                // A fixed menu's explicit item list is complete. New bundled buttons must not
                // collide with an administrator's existing slots or a smaller inventory.
                ConfigurationSection items=actual.getConfigurationSection("items");
                ConfigurationSection defaultItems=fallback.getConfigurationSection("items");
                if(items!=null&&defaultItems!=null)for(String item:new HashSet<>(defaultItems.getKeys(false)))
                    if(!items.isConfigurationSection(item))fallback.set("items."+item,null);
                actual.setDefaults(fallback);actual.options().copyDefaults(true);
                loaded.put(name,actual);
            }
            YamlConfiguration result=new YamlConfiguration();
            copy(loaded.get("common"),result,"");
            for(String screen:FILES){
                if(screen.equals("common"))continue;
                YamlConfiguration file=loaded.get(screen);
                result.set("titles."+screen,file.getString("title"));
                copyItems(file,result,screen);
                if(screen.equals("main")||screen.equals("guest")){
                    result.set(screen+".size",file.getInt("size"));
                }else{
                    for(String key:List.of("size","page-size","content-slots"))result.set("screens."+screen+"."+key,file.get(key));
                    copy(file.getConfigurationSection("navigation"),result,"menu-navigation."+screen+".");
                    copy(file.getConfigurationSection("styles"),result,"menu-styles."+screen+".");
                    if(screen.equals("role"))copy(file.getConfigurationSection("role-actions"),result,"role-actions.");
                }
            }
            return result;
        }

        private static void copyItems(YamlConfiguration file,YamlConfiguration result,String screen)throws IOException{
            if(!file.contains("items"))return;
            ConfigurationSection items=file.getConfigurationSection("items");
            if(items==null)throw new IOException("Invalid items collection in menus/"+screen+".yml");
            result.createSection(screen+".items");
            for(String id:items.getKeys(false)){
                if(!items.isConfigurationSection(id))throw new IOException("Invalid item in menus/"+screen+".yml");
                // Retain even an empty item so normal style validation cannot silently skip it.
                result.createSection(screen+".items."+id);
            }
            copy(items,result,screen+".items.");
        }

        private static YamlConfiguration parse(byte[] bytes)throws IOException,org.bukkit.configuration.InvalidConfigurationException{
            YamlConfiguration yaml=new YamlConfiguration();yaml.options().parseComments(true);
            try(Reader input=new InputStreamReader(new ByteArrayInputStream(bytes),StandardCharsets.UTF_8)){yaml.load(input);}
            return yaml;
        }
        private static void writeNew(Path target,byte[] bytes)throws IOException{
            Path temporary=Files.createTempFile(target.getParent(),".menu-",".tmp");
            try{
                Files.write(temporary,bytes,StandardOpenOption.TRUNCATE_EXISTING);
                // No REPLACE_EXISTING: an administrator's existing screen is never overwritten.
                Files.move(temporary,target);
            }finally{Files.deleteIfExists(temporary);}
        }
        private static void copy(ConfigurationSection from,YamlConfiguration to,String prefix){
            if(from==null)return;
            for(String key:from.getKeys(true)){
                String path=prefix+key;
                if(!from.isConfigurationSection(key))to.set(path,from.get(key));
                else if(!to.isConfigurationSection(path))to.createSection(path);
            }
        }
    }
}
