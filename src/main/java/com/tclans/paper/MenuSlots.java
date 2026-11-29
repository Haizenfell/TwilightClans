package com.tclans.paper;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Strict, bounded expansion of administrator-owned zero-based inventory slots. */
final class MenuSlots {
    private static final Pattern RANGE=Pattern.compile("([0-9]+)\\s*-\\s*([0-9]+)");
    private MenuSlots(){}

    static List<Integer> parse(Object configured,int size,String path){
        List<?> entries=configured instanceof List<?> list?list:java.util.Collections.singletonList(configured);
        if(entries.isEmpty())throw invalid(path);
        Set<Integer> result=new LinkedHashSet<>();
        for(Object entry:entries){
            long first,last;
            if(entry instanceof Byte||entry instanceof Short||entry instanceof Integer||entry instanceof Long){
                first=last=((Number)entry).longValue();
            }else if(entry instanceof String text){
                String value=text.strip();
                var range=RANGE.matcher(value);
                try{
                    if(range.matches()){first=Long.parseLong(range.group(1));last=Long.parseLong(range.group(2));}
                    else if(value.matches("[0-9]+")){first=last=Long.parseLong(value);}
                    else throw invalid(path);
                }catch(NumberFormatException failure){throw invalid(path);}
            }else throw invalid(path);
            // Bound endpoints before iterating, even for extremely large configured ranges.
            if(first<0||last<first||last>=size)throw invalid(path);
            for(int slot=(int)first;slot<=last;slot++)if(!result.add(slot))throw invalid(path);
        }
        return List.copyOf(result);
    }
    private static IllegalArgumentException invalid(String path){
        return new IllegalArgumentException("menus/: Invalid, duplicate or out-of-bounds slot at "+path);
    }
}
