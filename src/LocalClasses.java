import java.lang.reflect.Proxy;
import java.rmi.server.RMIClassLoaderSpi;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where Java's RMI, and MonALISA's library through it, gets a class that an answer names: from the class path and from nowhere
 * else. The address that comes with the answer is not used. Java 24 and later do the same of their own accord. Chosen by the
 * system property java.rmi.server.RMIClassLoaderSpi, which Java has for this (docs/decisions/0015). Public, as Java makes one.
 */
public final class LocalClasses extends RMIClassLoaderSpi {
    private static final Set<String> MISSING = ConcurrentHashMap.newKeySet();

    @Override
    public Class<?> loadClass(String codebase, String name, ClassLoader defaultLoader) throws ClassNotFoundException {
        if (defaultLoader != null) {
            try {
                return Class.forName(name, false, defaultLoader);
            } catch (ClassNotFoundException e) {
                // then by the thread's own loader, as Java's provider does
            }
        }
        try {
            return Class.forName(name, false, ours());
        } catch (ClassNotFoundException e) {
            if (MISSING.add(name)) Log.line("MonALISA answers with a class that this image does not have: %s (docs/decisions/0015)", name);
            throw e;
        }
    }

    @Override
    @SuppressWarnings("deprecation") // what RMI asks for
    public Class<?> loadProxyClass(String codebase, String[] interfaces, ClassLoader defaultLoader) throws ClassNotFoundException {
        Class<?>[] types = new Class<?>[interfaces.length];
        for (int i = 0; i < types.length; i++) types[i] = loadClass(codebase, interfaces[i], defaultLoader);
        try {
            return Proxy.getProxyClass(ours(), types);
        } catch (IllegalArgumentException e) {
            throw new ClassNotFoundException("no proxy of these interfaces", e);
        }
    }

    @Override
    public ClassLoader getClassLoader(String codebase) {
        return ours();
    }

    @Override
    public String getClassAnnotation(Class<?> type) {
        return null; // we name no address either
    }

    private static ClassLoader ours() {
        ClassLoader of = Thread.currentThread().getContextClassLoader();
        return of == null ? ClassLoader.getSystemClassLoader() : of;
    }
}
