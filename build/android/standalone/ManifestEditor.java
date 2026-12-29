import com.android.aapt.Resources.Item;
import com.android.aapt.Resources.Primitive;
import com.android.aapt.Resources.XmlAttribute;
import com.android.aapt.Resources.XmlElement;
import com.android.aapt.Resources.XmlNode;
import java.nio.file.Files;
import java.nio.file.Paths;

/** Host tool. Install the standalone launcher and report provider in aapt2's proto manifest. */
public final class ManifestEditor {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";
    private static final String PERMISSION = "android.permission.MANAGE_EXTERNAL_STORAGE";
    private static final String UNITY = "com.unity3d.player.UnityPlayerActivity";
    private static final String LAUNCHER = "com.bepinex.android.tools.StorageActivity";

    private static XmlAttribute name(String value) {
        return stringAttribute("name", 0x01010003, value);
    }

    private static XmlAttribute stringAttribute(String key, int id, String value) {
        return XmlAttribute.newBuilder().setNamespaceUri(ANDROID).setName(key)
            .setResourceId(id).setValue(value)
            .setCompiledItem(Item.newBuilder().setStr(
                com.android.aapt.Resources.String.newBuilder().setValue(value))).build();
    }

    private static XmlAttribute flag(String key, int id, boolean value) {
        return XmlAttribute.newBuilder().setNamespaceUri(ANDROID).setName(key)
            .setResourceId(id).setValue(Boolean.toString(value))
            .setCompiledItem(Item.newBuilder().setPrim(Primitive.newBuilder().setBooleanValue(value))).build();
    }

    private static void addReportProvider(XmlElement.Builder manifest, XmlElement.Builder app) {
        String pkg = manifest.getAttributeList().stream().filter(a -> a.getName().equals("package"))
            .findFirst().orElseThrow().getValue();
        if (pkg.isEmpty()) throw new IllegalArgumentException("Missing package name");
        app.addChild(XmlNode.newBuilder().setElement(XmlElement.newBuilder().setName("provider")
            .addAttribute(name("com.bepinex.android.tools.ReportProvider"))
            .addAttribute(stringAttribute("authorities", 0x01010018, pkg + ".bepinex.reports"))
            .addAttribute(flag("exported", 0x01010010, false))
            .addAttribute(flag("grantUriPermissions", 0x0101001b, true))));
    }

    private static String nameOf(XmlElement element) {
        for (XmlAttribute attr : element.getAttributeList()) {
            if (attr.getResourceId() == 0x01010003) {
                return attr.getValue().isEmpty() ? attr.getCompiledItem().getStr().getValue() : attr.getValue();
            }
        }
        return "";
    }

    private static boolean isLauncher(XmlElement filter) {
        if (!filter.getName().equals("intent-filter")) return false;
        boolean main = false, launcher = false;
        for (XmlNode child : filter.getChildList()) {
            XmlElement e = child.getElement();
            main |= e.getName().equals("action") && nameOf(e).equals("android.intent.action.MAIN");
            launcher |= e.getName().equals("category") && nameOf(e).equals("android.intent.category.LAUNCHER");
        }
        return main && launcher;
    }

    private static void redirectLauncher(XmlElement.Builder app) {
        XmlElement.Builder gate = XmlElement.newBuilder().setName("activity").addAttribute(name(LAUNCHER));
        XmlAttribute exported = flag("exported", 0x01010010, true);
        gate.addAttribute(exported);

        for (int i = 0; i < app.getChildCount(); i++) {
            XmlElement node = app.getChild(i).getElement();
            if (!node.getName().equals("activity") || !nameOf(node).equals(UNITY)) continue;
            XmlElement.Builder unity = app.getChildBuilder(i).getElementBuilder();
            boolean hasExported = false;
            for (XmlAttribute attr : node.getAttributeList()) {
                if (attr.getName().equals("screenOrientation")) gate.addAttribute(attr);
                if (attr.getName().equals("exported")) hasExported = true;
            }
            // Retain Unity's previous explicit launch behavior after removing its launcher filter.
            if (!hasExported) unity.addAttribute(exported);
            for (int j = unity.getChildCount() - 1; j >= 0; j--) {
                if (!isLauncher(unity.getChild(j).getElement())) continue;
                gate.addChild(unity.getChild(j));
                unity.removeChild(j);
            }
        }
        if (gate.getChildCount() != 1) throw new IllegalArgumentException("Expected one Unity launcher");
        app.addChild(XmlNode.newBuilder().setElement(gate));
    }

    private static void enableAndroid10Storage(XmlElement.Builder app) {
        XmlAttribute legacy = flag("requestLegacyExternalStorage", 0x01010603, true);
        for (int i = 0; i < app.getAttributeCount(); i++) {
            if (app.getAttribute(i).getResourceId() == legacy.getResourceId()) {
                app.setAttribute(i, legacy);
                return;
            }
        }
        app.addAttribute(legacy);
    }

    public static void main(String[] args) throws Exception {
        XmlNode.Builder doc = XmlNode.parseFrom(Files.readAllBytes(Paths.get(args[0]))).toBuilder();
        XmlElement.Builder manifest = doc.getElementBuilder();
        int application = -1;
        for (int i = 0; i < manifest.getChildCount(); i++) {
            XmlElement e = manifest.getChild(i).getElement();
            if (e.getName().equals("application")) application = i;
            if (e.getName().equals("uses-permission") && nameOf(e).equals(PERMISSION))
                throw new IllegalArgumentException("Input already requests All files access");
        }
        if (application < 0) throw new IllegalArgumentException("No application");

        XmlElement.Builder app = manifest.getChildBuilder(application).getElementBuilder();
        for (XmlAttribute attr : app.getAttributeList()) {
            if (attr.getName().equals("extractNativeLibs") && !attr.getCompiledItem().getPrim().getBooleanValue())
                throw new IllegalArgumentException("Standalone launch requires extracted native libraries");
        }
        enableAndroid10Storage(app);
        redirectLauncher(app);
        addReportProvider(manifest, app);
        manifest.addChild(application, XmlNode.newBuilder().setElement(
            XmlElement.newBuilder().setName("uses-permission").addAttribute(name(PERMISSION))));
        Files.write(Paths.get(args[1]), doc.build().toByteArray());
    }
}
