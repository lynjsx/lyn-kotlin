package dev.lyn.studio;


import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;

/**
 * What the code of a remote demo may use. Java has nothing any more that limits code while it runs (the security manager
 * is gone), but a class can only do what the classes and methods it names can do, and all of those names are in its
 * constant pool. So the compiled classes are held to a list of what computes and nothing else, before one of them is
 * loaded: there is no way in it to a file, a connection, another program, a thread, reflection or native code. What isn't
 * listed is refused, whatever it can do. The limits of the process and, on macOS, the system's sandbox come on top
 * ({@link RemoteDemo}).
 */
final class DemoRules {
    private DemoRules() {}

    /**
     * {@code pkg.*} stands for the classes of a package, {@code pkg.Class} for one with its nested classes, and
     * {@code pkg.Class#a,b} for its members a and b only (its constructor is {@code <init>}).
     */
    private static final String[] LISTED = {
        "java.lang.{Object,String,CharSequence,Character,Number,Byte,Short,Integer,Long,Float,Double,Boolean,Void,Math,StrictMath,StringBuilder,StringBuffer,"
            + "Iterable,Comparable,Enum,Record,Runnable,AutoCloseable,Cloneable,StackTraceElement,Appendable,MatchException}",
        "java.lang.{Throwable,Exception,RuntimeException,Error,AssertionError,StackOverflowError,OutOfMemoryError,VirtualMachineError,IncompatibleClassChangeError,NoSuchFieldError,"
            + "ArithmeticException,ArrayIndexOutOfBoundsException,ArrayStoreException,ClassCastException,CloneNotSupportedException,EnumConstantNotPresentException,"
            + "IllegalArgumentException,IllegalStateException,IndexOutOfBoundsException,InterruptedException,NegativeArraySizeException,NullPointerException,"
            + "NumberFormatException,StringIndexOutOfBoundsException,UnsupportedOperationException}",
        "java.lang.System#currentTimeMillis,nanoTime,lineSeparator,arraycopy,identityHashCode,out,err",
        "java.lang.Class#getName,getSimpleName,isInstance,cast,getEnumConstants,desiredAssertionStatus",
        // What javac writes for a lambda, a + of texts, a record and a switch; MethodHandles only by name
        "java.lang.invoke.{LambdaMetafactory,StringConcatFactory}#metafactory,altMetafactory,makeConcat,makeConcatWithConstants",
        "java.lang.runtime.{ObjectMethods,SwitchBootstraps}", "java.lang.invoke.MethodHandles#",
        "java.math.*", "java.text.*", "java.time.*", "java.time.chrono.*", "java.time.format.*", "java.time.temporal.*", "java.time.zone.*",
        "java.util.function.*", "java.util.regex.*", "java.util.stream.*", "java.util.concurrent.atomic.*",
        "java.util.{AbstractCollection,AbstractList,AbstractMap,AbstractQueue,AbstractSequentialList,AbstractSet,ArrayDeque,ArrayList,Arrays,Base64,BitSet,Calendar,"
            + "Collection,Collections,Comparator,ConcurrentModificationException,Currency,Date,Deque,Dictionary,DoubleSummaryStatistics,EmptyStackException,"
            + "EnumMap,EnumSet,Enumeration,GregorianCalendar,HashMap,HashSet,Hashtable,HexFormat,IdentityHashMap,IllegalFormatException,IntSummaryStatistics,Iterator,"
            + "LinkedHashMap,LinkedHashSet,LinkedList,List,ListIterator,Locale,LongSummaryStatistics,Map,NavigableMap,NavigableSet,NoSuchElementException,Objects,"
            + "Optional,OptionalDouble,OptionalInt,OptionalLong,PrimitiveIterator,PriorityQueue,Queue,Random,RandomAccess,SequencedCollection,SequencedMap,SequencedSet,"
            + "Set,SimpleTimeZone,SortedMap,SortedSet,Spliterator,Spliterators,SplittableRandom,Stack,StringJoiner,StringTokenizer,TimeZone,TreeMap,TreeSet,UUID,Vector,WeakHashMap}",
        "java.util.concurrent.{ConcurrentHashMap,ConcurrentLinkedDeque,ConcurrentLinkedQueue,ConcurrentMap,ConcurrentSkipListMap,ConcurrentSkipListSet,"
            + "CopyOnWriteArrayList,CopyOnWriteArraySet,ThreadLocalRandom,TimeUnit}",
        "java.io.{Serializable,Closeable,IOException,UncheckedIOException,UnsupportedEncodingException,StringReader,StringWriter,ByteArrayInputStream,ByteArrayOutputStream}",
        "java.io.PrintStream#print,println,printf,format,append", // (its constructors open files)
        "java.nio.charset.{Charset,StandardCharsets}", "java.net.{URLEncoder,URLDecoder}",
        "dev.lyn.runtime.{LynNode,LynCall,ZIndex}", "dev.lyn.json.LynJson", "dev.lyn.{LynErrors}",
        "dev.lyn.runtime.ComponentContext#current,nextIslandId,registerIsland,contextStore", "dev.lyn.runtime.ContextStore",
        "dev.lyn.runtime.Page#title,head,meta,status,header,redirect,redirectExternal,redirectLocal,isLocalPath,path,query,queryInt,queryLong,queryDouble,queryBool,param,paramInt,paramLong",
        "dev.lyn.util.Java8#listOf,setOf,mapOf,linkedMap,stringMap,repeat,isBlank",
        "dev.lyn.runtime.LynBase#<init>,mapOf,stringMap,listOf,rawHtml,renderComponent,sanitizeUrl,sanitizeSrcset,truthy,str,num,eq,ne,get,size,len,isEmpty,upper,lower,trim,"
            + "contains,join,map,filter,find,any,count,concat,startsWith,endsWith,split,sort,sortBy,reverse,keys,values,min,max,sum,toInt,ceilDiv,range,slice,withKey,fieldErrors,"
            + "without,zIndex,zIndexNext,zIndexRelease,liveNotify,navigate,isAllowed,is_allowed,validate,_isBooleanAttr,_textareaValue,_selectOptions,_esc,_attrEsc,_renderChild,_rawChild,"
            + "_renderAttr,_prop,_mapOf,_contextGet,_liveSpec",
    };
    /** By class or {@code package.*}: the members that may be used, or null for all of them. */
    private static final Map<String, Set<String>> RULES = new HashMap<>();

    static {
        for (String line : LISTED) {
            int hash = line.indexOf('#'), open = line.indexOf('{');
            String names = hash < 0 ? line : line.substring(0, hash);
            Set<String> members = hash < 0 ? null : new HashSet<>(Arrays.asList(line.substring(hash + 1).split(",")));
            String pkg = open < 0 ? "" : names.substring(0, open);
            for (String name : (open < 0 ? names : names.substring(open + 1, names.indexOf('}'))).split(",")) RULES.put(pkg + name, members);
        }
    }

    /** Refuses {@code classes} (by name, as javac wrote them) when they use something that isn't listed above. */
    static void check(Map<String, byte[]> classes) {
        Map<String, Pool> own = new HashMap<>();
        for (byte[] b : classes.values()) {
            Pool p = new Pool(b);
            own.put(p.name, p);
        }
        for (Pool p : own.values()) {
            for (String c : p.classes) if (!own.containsKey(c) && !listed(c)) throw no(c);
            for (String[] m : p.members) member(own, m[0], m[1], m[2]);
        }
    }

    private static IllegalArgumentException no(String what) {
        return new IllegalArgumentException("a demo may not use " + what);
    }

    private static void member(Map<String, Pool> own, String owner, String name, String type) {
        Pool p = own.get(owner);
        if (p == null) {
            if (!listed(owner)) throw no(owner);
            if (!allows(owner, name)) throw no(owner + (name.equals("<init>") ? " with new" : "." + name));
            return;
        }
        // javac names the demo's own class for what that inherits: it counts as the class it is from
        if (p.declared.contains(name + type)) return;
        for (String parent : p.parents) {
            if (own.containsKey(parent)) member(own, parent, name, type);
        }
    }

    /** Whether a demo may use this member of that class. */
    static boolean allows(String cls, String member) {
        Set<String> members = rule(cls);
        return listed(cls) && (members == null || members.contains(member));
    }

    private static boolean listed(String cls) {
        return RULES.containsKey(outer(cls)) || RULES.containsKey(cls.substring(0, cls.lastIndexOf('.') + 1) + "*");
    }

    private static Set<String> rule(String cls) { return RULES.get(outer(cls)); }

    private static String outer(String cls) {
        int nested = cls.indexOf('$');
        return nested < 0 ? cls : cls.substring(0, nested);
    }

    /** What a class file names: classes, and members with the class they are asked of. Names have dots. */
    private static final class Pool {
        String name;
        /** Its superclass and interfaces. */
        final List<String> parents = new ArrayList<>();
        final Set<String> classes = new TreeSet<>(), declared = new HashSet<>();
        final List<String[]> members = new ArrayList<>();

        Pool(byte[] file) {
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(file))) {
                in.skipBytes(8);
                int n = in.readUnsignedShort();
                String[] text = new String[n];
                int[] tag = new int[n], a = new int[n], b = new int[n];
                for (int i = 1; i < n; i++) {
                    tag[i] = in.readUnsignedByte();
                    switch (tag[i]) {
                        case 1: text[i] = in.readUTF(); break;
                        case 3: case 4: in.readInt(); break; // int, float
                        case 5: case 6: in.readLong(); i++; break; // long and double take two places
                        case 7: case 8: case 16: a[i] = in.readUnsignedShort(); break; // class, text, method type
                        case 9: case 10: case 11: case 12: a[i] = in.readUnsignedShort(); b[i] = in.readUnsignedShort(); break; // field, method, interface method; name and type
                        case 15: in.readUnsignedByte(); in.readUnsignedShort(); break; // a method handle: of one of those members
                        case 17: case 18: in.readUnsignedShort(); in.readUnsignedShort(); break; // made by a bootstrap method, which is a method handle
                        default: throw new IOException("constant " + tag[i]);
                    }
                }
                for (int i = 1; i < n; i++) {
                    if (tag[i] == 7) {
                        String c = element(text[a[i]]);
                        if (c != null) classes.add(c);
                    } else if (tag[i] >= 9 && tag[i] <= 11) {
                        String owner = element(text[a[a[i]]]);
                        // (an array has what Object has)
                        members.add(new String[] { owner == null || text[a[a[i]]].startsWith("[") ? "java.lang.Object" : owner, text[a[b[i]]], text[b[b[i]]] });
                    }
                }
                in.readUnsignedShort();
                name = element(text[a[in.readUnsignedShort()]]);
                parents.add(element(text[a[in.readUnsignedShort()]]));
                for (int i = in.readUnsignedShort(); i > 0; i--) parents.add(element(text[a[in.readUnsignedShort()]]));
                for (int kind = 0; kind < 2; kind++) { // fields, methods
                    for (int i = in.readUnsignedShort(); i > 0; i--) {
                        in.readUnsignedShort();
                        declared.add(text[in.readUnsignedShort()] + text[in.readUnsignedShort()]);
                        for (int more = in.readUnsignedShort(); more > 0; more--) {
                            in.readUnsignedShort();
                            in.skipBytes(in.readInt());
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                throw new IllegalArgumentException("a class of the demo can't be read", e);
            }
        }

        /** java.lang.String for java/lang/String and [[Ljava/lang/String;, null for an array of numbers. */
        private static String element(String internal) {
            int dims = 0;
            while (internal.charAt(dims) == '[') dims++;
            if (dims > 0 && internal.charAt(dims) != 'L') return null;
            return (dims == 0 ? internal : internal.substring(dims + 1, internal.length() - 1)).replace('/', '.');
        }
    }
}
