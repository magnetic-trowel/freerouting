package app.freerouting.settings;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

import app.freerouting.settings.sources.CliSettings;
import app.freerouting.settings.sources.DefaultSettings;
import org.junit.jupiter.api.Test;

/** CLI plumbing, default and cloning of router.autorouter.neckdown_net_classes. */
class NeckdownNetClassesSettingsTest {

  @Test
  void cliFlagReachesRouterSettings() {
    CliSettings cli =
        new CliSettings(new String[] {"--router.autorouter.neckdown_net_classes=POWER,HV"});
    assertArrayEquals(
        new String[] {"POWER", "HV"}, cli.getSettings().autorouter.neckdownNetClasses);
  }

  @Test
  void defaultIsEmpty() {
    RouterSettings defaults = new SettingsMerger(new DefaultSettings()).merge();
    assertEquals(0, defaults.autorouter.neckdownNetClasses.length);
    assertNull(new RouterSettings().autorouter.neckdownNetClasses);
  }

  @Test
  void cloneCopiesTheList() {
    RouterSettings settings = new RouterSettings();
    settings.autorouter.neckdownNetClasses = new String[] {"POWER"};
    RouterSettings copy = settings.clone();
    assertArrayEquals(new String[] {"POWER"}, copy.autorouter.neckdownNetClasses);
    assertNotSame(settings.autorouter.neckdownNetClasses, copy.autorouter.neckdownNetClasses);
  }
}
