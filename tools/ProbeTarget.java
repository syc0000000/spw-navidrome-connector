import com.nbbnbb.spw.navidrome.host.HostConfigTarget;

/** 离线自检：宿主配置页 Composable 的调用点能不能解析出来（不启动宿主）。 */
public final class ProbeTarget {
    public static void main(String[] args) throws Exception {
        HostConfigTarget.Target t = HostConfigTarget.resolve(ProbeTarget.class.getClassLoader());
        System.out.println("owner   = " + t.ownerClass());
        System.out.println("method  = " + t.methodName());
        System.out.println("caller  = " + t.callerClass());
        System.out.println("params  = " + t.paramTypes());
        System.out.println("route   = " + t.routeClass().getName());
        System.out.println("pluginId= " + t.pluginId());
    }
}
