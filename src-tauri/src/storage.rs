use mcboys_dsp::params::RackParams;
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use std::path::Path;

fn default_true() -> bool {
    true
}

fn default_mic_engine() -> String {
    "auto".to_string()
}

fn default_udp_send_mode() -> String {
    "raw".to_string()
}

fn default_discord_aec_mode() -> String {
    "auto".to_string()
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default)]
pub struct UserProfile {
    pub username: String,
    pub troll_title: String,
    pub accent_color: String,
    pub avatar_data_url: String,
    pub banner_url: String,
    pub onboarded: bool,
    pub total_troll_secs: u64,
    pub loudest_peak: f32,
    pub presets_used: u64,
    pub sessions: u64,
    pub badges: Vec<String>,
}

impl Default for UserProfile {
    fn default() -> Self {
        Self {
            username: "TRP".to_string(),
            troll_title: "✦·₊ Ear Destroyer".to_string(),
            accent_color: "#4DB8FF".to_string(),
            avatar_data_url: "/assets/avatar_default.jpg".to_string(),
            banner_url: "/assets/banner_default.mp4".to_string(),
            onboarded: false,
            total_troll_secs: 0,
            loudest_peak: 0.0,
            presets_used: 0,
            sessions: 0,
            badges: vec!["First Boot".to_string()],
        }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default)]
pub struct AppSettings {
    pub selected_mic: Option<String>,
    pub output_mode: String, // "discord" | "native" | "udp"
    pub monitor_enabled: bool,
    #[serde(default = "default_true")]
    pub discord_aec_enabled: bool,
    #[serde(default = "default_discord_aec_mode")]
    pub discord_aec_mode: String, // "auto" | "on" | "off"
    #[serde(default = "default_mic_engine")]
    pub mic_engine: String, // "auto" | "wasm" | "native_feed"
    #[serde(default)]
    pub allow_clean_on_fail: bool,
    #[serde(default = "default_true")]
    pub force_phone_mic_with_bt: bool,
    #[serde(default = "default_true")]
    pub pip_in_call: bool,
    #[serde(default)]
    pub force_wasm_fail_debug: bool,
    #[serde(default = "default_udp_send_mode")]
    pub udp_send_mode: String, // "raw" | "processed"
    #[serde(default)]
    pub tutorial_seen: bool,
    pub udp_target: String, // e.g. "192.168.1.50:48720"
    pub auto_start: bool,
    pub volume_push_to_destroy: bool,
    pub overlay_enabled: bool,
    pub overlay_x: i32,
    pub overlay_y: i32,
    pub active_preset_idx: u32,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            selected_mic: None,
            output_mode: "discord".to_string(),
            monitor_enabled: false,
            discord_aec_enabled: true,
            discord_aec_mode: "auto".to_string(),
            mic_engine: "auto".to_string(),
            allow_clean_on_fail: false,
            force_phone_mic_with_bt: true,
            pip_in_call: true,
            force_wasm_fail_debug: false,
            udp_send_mode: "raw".to_string(),
            tutorial_seen: false,
            udp_target: "192.168.1.100:48720".to_string(),
            auto_start: false,
            volume_push_to_destroy: false,
            overlay_enabled: false,
            overlay_x: 24,
            overlay_y: 260,
            active_preset_idx: 1,
        }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct CustomPreset {
    pub name: String,
    pub params: RackParams,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct PersistedBundle {
    pub profile: UserProfile,
    pub settings: AppSettings,
    pub rack: RackParams,
    pub custom_presets: Vec<CustomPreset>,
}

pub struct SqliteStore {
    conn: Connection,
}

impl SqliteStore {
    pub fn open(db_path: &Path) -> Result<Self, String> {
        if let Some(parent) = db_path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let conn = Connection::open(db_path)
            .or_else(|_| Connection::open_in_memory())
            .map_err(|e| e.to_string())?;
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL);
             CREATE TABLE IF NOT EXISTS custom_presets (name TEXT PRIMARY KEY, json TEXT NOT NULL);",
        )
        .map_err(|e| e.to_string())?;
        Ok(Self { conn })
    }

    pub fn open_in_memory_fallback() -> Self {
        let conn = Connection::open_in_memory().expect("in-memory sqlite");
        let _ = conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL);
             CREATE TABLE IF NOT EXISTS custom_presets (name TEXT PRIMARY KEY, json TEXT NOT NULL);",
        );
        Self { conn }
    }

    fn load_json<T: serde::de::DeserializeOwned + Default>(&self, key: &str) -> T {
        let res: Result<String, _> = self
            .conn
            .query_row("SELECT v FROM kv WHERE k = ?1", params![key], |row| row.get(0));
        match res {
            Ok(s) => serde_json::from_str(&s).unwrap_or_default(),
            Err(_) => T::default(),
        }
    }

    fn save_json<T: Serialize>(&self, key: &str, val: &T) -> Result<(), String> {
        let json = serde_json::to_string(val).map_err(|e| e.to_string())?;
        self.conn
            .execute(
                "INSERT INTO kv (k, v) VALUES (?1, ?2) ON CONFLICT(k) DO UPDATE SET v = excluded.v",
                params![key, json],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn load_bundle(&self) -> PersistedBundle {
        let mut custom_presets = Vec::new();
        if let Ok(mut stmt) = self
            .conn
            .prepare("SELECT name, json FROM custom_presets ORDER BY name")
        {
            if let Ok(rows) = stmt.query_map([], |row| {
                Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
            }) {
                for r in rows.flatten() {
                    if let Ok(p) = serde_json::from_str::<RackParams>(&r.1) {
                        custom_presets.push(CustomPreset {
                            name: r.0,
                            params: p,
                        });
                    }
                }
            }
        }
        PersistedBundle {
            profile: self.load_json("profile"),
            settings: self.load_json("settings"),
            rack: self.load_json("rack"),
            custom_presets,
        }
    }

    pub fn save_profile(&self, profile: &UserProfile) -> Result<(), String> {
        self.save_json("profile", profile)
    }

    pub fn save_settings(&self, settings: &AppSettings) -> Result<(), String> {
        self.save_json("settings", settings)
    }

    pub fn save_rack(&self, rack: &RackParams) -> Result<(), String> {
        self.save_json("rack", rack)
    }

    pub fn upsert_custom_preset(&self, name: &str, rack: &RackParams) -> Result<(), String> {
        let json = serde_json::to_string(rack).map_err(|e| e.to_string())?;
        self.conn
            .execute(
                "INSERT INTO custom_presets (name, json) VALUES (?1, ?2) ON CONFLICT(name) DO UPDATE SET json = excluded.json",
                params![name, json],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }
}
