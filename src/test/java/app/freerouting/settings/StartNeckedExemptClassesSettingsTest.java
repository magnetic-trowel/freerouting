package app.freerouting.settings;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

import app.freerouting.settings.sources.CliSettings;
import app.freerouting.settings.sources.DefaultSettings;
import org.junit.jupiter.api.Test;

/** CLI plumbing, default and cloning of router.autorouter.start_necked_exempt_classes. */
class StartNeckedExemptClassesSettingsTest {

  @Test
  void cliFlagReachesRouterSettings() {
    CliSettings cli =
        new CliSettings(new String[] {"--router.autorouter.start_necked_exempt_classes=POWER,HV"});
    assertArrayEquals(
        new String[] {"POWER", "HV"}, cli.getSettings().autorouter.startNeckedExemptClasses);
  }

  @Test
  void defaultIsEmpty() {
    RouterSettings defaults = new SettingsMerger(new DefaultSettings()).merge();
    assertEquals(0, defaults.autorouter.startNeckedExemptClasses.length);
    assertNull(new RouterSettings().autorouter.startNeckedExemptClasses);
  }

  @Test
  void cloneCopiesTheList() {
    RouterSettings settings = new RouterSettings();
    settings.autorouter.startNeckedExemptClasses = new String[] {"POWER"};
    RouterSettings copy = settings.clone();
    assertArrayEquals(new String[] {"POWER"}, copy.autorouter.startNeckedExemptClasses);
    assertNotSame(
        settings.autorouter.startNeckedExemptClasses, copy.autorouter.startNeckedExemptClasses);
  }
}
