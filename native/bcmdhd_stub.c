// SPDX-License-Identifier: GPL-2.0
/*
 * Danpung-Only-WiFidriver (단풍전용와이파이드라이버) — Wi-Fi HAL stand-in for Gen5W head units without a built-in Wi-Fi chip.
 *
 * The stock Android 4.4 Wi-Fi HAL (libhardware_legacy) treats the Wi-Fi driver as the module "bcmdhd":
 *   - is_wifi_driver_loaded() needs wlan.driver.status=ok and reads ONLY the first line of /proc/modules,
 *     which must start with "bcmdhd" (the most recently loaded module is listed first),
 *   - wifi_load_driver() inserts it when missing, wifi_unload_driver() removes it,
 *   - netd's "softap fwreload" writes the AP firmware path to /sys/module/bcmdhd/parameters/firmware_path.
 * On these cars the real network device is wlan0 from the USB dongle driver (8851bu / 88x2bu), which stays loaded.
 * This module only answers the HAL: it loads when a wireless wlan0 exists, accepts the firmware/nvram path writes,
 * and unloads cleanly. It touches no hardware and no network device. The package's service keeps it on the first
 * line of /proc/modules (it is loaded after the dongle driver and reloaded if another module gets above it).
 */
#include <linux/module.h>
#include <linux/moduleparam.h>
#include <linux/netdevice.h>
#include <net/net_namespace.h>

static char firmware_path[256];
static char nvram_path[256];
static char iface_name[IFNAMSIZ];      /* accepted like the real bcmdhd's interface prefix, not used */
static char check_iface[IFNAMSIZ] = "wlan0";
static int danpungwifi_stub = 1;      /* read-only marker: tells our scripts this bcmdhd is the stand-in */

module_param_string(firmware_path, firmware_path, sizeof(firmware_path), 0664);
MODULE_PARM_DESC(firmware_path, "accepted from the Wi-Fi HAL, not used");
module_param_string(nvram_path, nvram_path, sizeof(nvram_path), 0664);
MODULE_PARM_DESC(nvram_path, "accepted from the Wi-Fi HAL, not used");
module_param_string(iface_name, iface_name, sizeof(iface_name), 0444);
MODULE_PARM_DESC(iface_name, "accepted from the Wi-Fi HAL, not used");
module_param_string(check_iface, check_iface, sizeof(check_iface), 0444);
MODULE_PARM_DESC(check_iface, "network device that must exist (default wlan0)");
module_param(danpungwifi_stub, int, 0444);
MODULE_PARM_DESC(danpungwifi_stub, "always 1: this is the Danpung-Only-WiFidriver stand-in");

static int __init danpungwifi_hal_init(void)
{
	struct net_device *wlan_dev = dev_get_by_name(&init_net, check_iface);
	bool usable;

	if (!wlan_dev) {
		pr_info("bcmdhd(danpungwifi): %s not present, refusing load\n", check_iface);
		return -ENODEV;
	}
	/* a wireless netdev that belongs to a real (USB) device */
	usable = wlan_dev->ieee80211_ptr != NULL && wlan_dev->dev.parent != NULL;
	dev_put(wlan_dev);
	if (!usable) {
		pr_info("bcmdhd(danpungwifi): %s is not a wireless device, refusing load\n", check_iface);
		return -ENODEV;
	}
	pr_info("bcmdhd(danpungwifi): HAL stand-in loaded for %s\n", check_iface);
	return 0;
}

static void __exit danpungwifi_hal_exit(void)
{
	pr_info("bcmdhd(danpungwifi): HAL stand-in unloaded\n");
}

module_init(danpungwifi_hal_init);
module_exit(danpungwifi_hal_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Wi-Fi HAL stand-in for a USB Wi-Fi dongle (Danpung-Only-WiFidriver)");
