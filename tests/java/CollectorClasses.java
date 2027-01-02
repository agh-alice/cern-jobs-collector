import java.rmi.server.RMIClassLoader;
import java.security.AllPermission;
import java.security.CodeSource;
import java.security.PermissionCollection;
import java.security.Permissions;
import java.security.Policy;

import net.jini.loader.ClassLoading;

/**
 * CollectorClasses ADDRESS CLASS...: what becomes of a class that an answer names together with an address, the way Java's RMI
 * asks for it and the way Jini does. With a security manager and every permission, as MonALISA's client sets them.
 */
final class CollectorClasses {
    private interface Way {
        Class<?> load(String address, String name) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        Policy.setPolicy(new Policy() {
            @Override
            public PermissionCollection getPermissions(CodeSource source) {
                Permissions all = new Permissions();
                all.add(new AllPermission());
                return all;
            }
        });
        System.setSecurityManager(new SecurityManager());
        for (int i = 1; i < args.length; i++) {
            said("rmi", args[i], args[0], RMIClassLoader::loadClass);
            said("jini", args[i], args[0], (address, name) -> ClassLoading.loadClass(address, name, null, false, null));
        }
        Class<?> proxy = RMIClassLoader.loadProxyClass(args[0], new String[] {"java.lang.Runnable"}, null);
        System.out.println("proxy " + Runnable.class.isAssignableFrom(proxy));
        System.out.println("annotation " + RMIClassLoader.getClassAnnotation(CollectorClasses.class));
    }

    private static void said(String way, String name, String address, Way how) throws Exception {
        String where;
        try {
            where = how.load(address, name).getClassLoader() == CollectorClasses.class.getClassLoader() ? "here" : "elsewhere";
        } catch (ClassNotFoundException e) {
            where = "not found";
        }
        System.out.println(way + " " + name + " " + where);
    }
}
