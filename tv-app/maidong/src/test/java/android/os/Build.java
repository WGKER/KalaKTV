package android.os;

/** 仅供 JVM 取证测试：mockable android.jar 的 Build 字段为 null，Media3 的 ParsableByteArray 会 NPE。 */
public class Build {
  public static final String FINGERPRINT = "robolectric";
  public static final String MANUFACTURER = "robolectric";
  public static final String MODEL = "robolectric";
  public static final String DEVICE = "robolectric";
  public static final String BRAND = "robolectric";
  public static final String PRODUCT = "robolectric";
  public static class VERSION {
    public static final int SDK_INT = 30;
    public static final String RELEASE = "11";
  }
}
