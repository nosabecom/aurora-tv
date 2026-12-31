# Provisioned configuration

`config.json` is this TV's configuration: the original tiles and controls, the large clock/greeting header, one
static wallpaper and the PIN lock button. Its values override the defaults built into the launcher's `config.xml`.

- **Wallpaper:** a single private `wallpaper.png` (or `wallpaper.jpg`), copied to the TV with `config.json` through
  the permission-protected theme provider. Rotation is off. Never add the image to this directory.
- **PIN lock:** `key_filter: true` with `app_keys: ["scan:362:lock"]` makes the remote's TV icon button lock the TV.
  `restore_key_services: true` lets the launcher re-enable its key helper after a force stop. The PIN is set on the
  TV or over ADB and never goes in this file.
- **Bridge:** the optional companion app connects the lock to Home Assistant. It is configured separately, and its
  broker address and credentials stay out of Git: see [bridge/README.md](../bridge/README.md).

Settings opens Android TV settings directly; Wi-Fi and Inputs remain visible. The dock stays Netflix,
Prime Video, Disney+, YouTube. Original library, reorder, tile-menu and module-card behavior remains.
No custom app-grid layout is added. Steps and rollback: [deployment](../docs/aurora-deployment.md).
