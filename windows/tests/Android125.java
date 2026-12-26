import java.lang.reflect.*;
import java.util.*;
import java.net.*;
import java.nio.file.*;
import kotlin.jvm.functions.Function1;

public class Android125 {
    static final String PKG = "com.fastdrop.transfer.protocol.";
    static Field field(Object x,String key) throws Exception {
        var f = x.getClass().getDeclaredField(key);
        f.setAccessible(true);
        return f;
    }
    static Object read(Object x,String key) throws Exception { return field(x,key).get(x); }
    static Object run(Object x,String method,Object... args) throws Exception {
        for (var m : x.getClass().getDeclaredMethods()) {
            if (!m.getName().equals(method) || m.getParameterCount() != args.length) continue;
            m.setAccessible(true);
            return m.invoke(x,args);
        }
        throw new NoSuchMethodException(method);
    }
    static Object load(String dir) throws Exception {
        var classes = Paths.get(dir,"app","build","intermediates","built_in_kotlinc");
        URL[] urls = {
            classes.resolve((dir.equals(".") || dir.endsWith("v122") || dir.endsWith("v123") || dir.endsWith("v124")) ? "release/compileReleaseKotlin/classes" : "debug/compileDebugKotlin/classes").toUri().toURL(),
            classes.resolve((dir.equals(".") || dir.endsWith("v122") || dir.endsWith("v123") || dir.endsWith("v124")) ? "releaseUnitTest/compileReleaseUnitTestKotlin/classes" : "debugUnitTest/compileDebugUnitTestKotlin/classes").toUri().toURL()
        };
        var loader = new URLClassLoader(urls,Android125.class.getClassLoader());
        var instance = loader.loadClass(PKG+"TransferTest").getConstructor().newInstance();
        run(instance,"init");
        return instance;
    }
    public static void main(String[] args) throws Exception {
        var t=load(".");
        try {
            var loader=t.getClass().getClassLoader();
            var key=read(t,"a");
            var client=loader.loadClass(PKG+"FastHttpClient").getConstructor(key.getClass()).newInstance(key);
            var prior=read(t,"peer");
            var pc=run(client,"fetchPeerInfo","127.0.0.1",Integer.parseInt(args[0]),args[1],null);
            if(!(boolean)run(pc,"getStreaming"))throw new AssertionError("streaming");
            field(t,"peer").set(t,pc);
            byte[] data=new byte[5*1024*1024+777];
            for(int i=0;i<data.length;i++)data[i]=(byte)(i%251);
            Object file=run(t,"file","data.bin",data,"相册");
            Object batch=Array.newInstance(file.getClass(),2);
            Array.set(batch,0,file);
            Array.set(batch,1,run(t,"file","empty",new byte[0],""));
            run(t,"send",batch);
            run(t,"done");
            System.out.println("PORT="+run(prior,"getPort"));
            System.out.flush();
            run(t,"approve",read(t,"rx"),false,(Function1<Object,Boolean>)(x->true));
            var saved=(Map<?,?>)read(read(t,"dst"),"saved");
            for(int i=0;i<400&&!saved.containsKey("empty");i++)Thread.sleep(25);
            if(!Arrays.equals(data,(byte[])saved.get("相册/data.bin"))||!saved.containsKey("empty"))throw new AssertionError(saved.keySet());
            System.out.println("Kotlin receive PASS");
            Thread.sleep(300);
        }finally{run(t,"close");}
    }
}
