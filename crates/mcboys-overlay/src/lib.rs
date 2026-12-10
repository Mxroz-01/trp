#[cfg(target_os = "android")]
mod android_jni {
    use jni::objects::{JClass, JObject, JString, JValue};
    use jni::JNIEnv;

    fn with_ctx<R, F>(f: F) -> Result<R, String>
    where
        F: FnOnce(&mut JNIEnv<'_>, &JObject<'_>) -> Result<R, String>,
    {
        let ctx = ndk_context::android_context();
        let vm = unsafe { jni::JavaVM::from_raw(ctx.vm().cast()) }.map_err(|e| e.to_string())?;
        let mut env = vm.attach_current_thread().map_err(|e| e.to_string())?;
        let activity = unsafe { JObject::from_raw(ctx.context().cast()) };
        f(&mut env, &activity)
    }

    fn load_app_class<'a>(
        env: &mut JNIEnv<'a>,
        context: &JObject<'_>,
        dotted_name: &str,
    ) -> Result<JClass<'a>, String> {
        let loader = env
            .call_method(context, "getClassLoader", "()Ljava/lang/ClassLoader;", &[])
            .and_then(|v| v.l())
            .map_err(|e| e.to_string())?;
        let jname = env.new_string(dotted_name).map_err(|e| e.to_string())?;
        let cls_obj = env
            .call_method(
                &loader,
                "loadClass",
                "(Ljava/lang/String;)Ljava/lang/Class;",
                &[JValue::Object(&jname)],
            )
            .and_then(|v| v.l())
            .map_err(|e| e.to_string())?;
        Ok(JClass::from(cls_obj))
    }

    pub fn call_void_str(method: &str, json_arg: Option<&str>) -> Result<(), String> {
        with_ctx(|env, activity| {
            let class = load_app_class(env, activity, "com.mcboys.mic.McBoysBridge")?;
            if let Some(arg) = json_arg {
                let jstr = env.new_string(arg).map_err(|e| e.to_string())?;
                env.call_static_method(
                    class,
                    method,
                    "(Landroid/content/Context;Ljava/lang/String;)V",
                    &[JValue::Object(activity), JValue::Object(&jstr)],
                )
                .map_err(|e| e.to_string())?;
            } else {
                env.call_static_method(
                    class,
                    method,
                    "(Landroid/content/Context;)V",
                    &[JValue::Object(activity)],
                )
                .map_err(|e| e.to_string())?;
            }
            Ok(())
        })
    }

    pub fn call_void_bool(method: &str, flag: bool) -> Result<(), String> {
        with_ctx(|env, activity| {
            let class = load_app_class(env, activity, "com.mcboys.mic.McBoysBridge")?;
            env.call_static_method(
                class,
                method,
                "(Landroid/content/Context;Z)V",
                &[JValue::Object(activity), JValue::Bool(u8::from(flag))],
            )
            .map_err(|e| e.to_string())?;
            Ok(())
        })
    }

    pub fn call_telemetry(in_peak: f32, out_peak: f32, is_live: bool) -> Result<(), String> {
        with_ctx(|env, activity| {
            let class = load_app_class(env, activity, "com.mcboys.mic.McBoysBridge")?;
            env.call_static_method(
                class,
                "updateTelemetry",
                "(FFZ)V",
                &[
                    JValue::Float(in_peak),
                    JValue::Float(out_peak),
                    JValue::Bool(u8::from(is_live)),
                ],
            )
            .map_err(|e| e.to_string())?;
            Ok(())
        })
    }

    pub fn call_str(method: &str) -> Result<String, String> {
        with_ctx(|env, activity| {
            let class = load_app_class(env, activity, "com.mcboys.mic.McBoysBridge")?;
            let obj = env
                .call_static_method(
                    class,
                    method,
                    "(Landroid/content/Context;)Ljava/lang/String;",
                    &[JValue::Object(activity)],
                )
                .and_then(|v| v.l())
                .map_err(|e| e.to_string())?;
            let jstr = JString::from(obj);
            let s: String = env.get_string(&jstr).map_err(|e| e.to_string())?.into();
            Ok(s)
        })
    }

    pub fn call_bool(method: &str) -> Result<bool, String> {
        with_ctx(|env, activity| {
            let class = load_app_class(env, activity, "com.mcboys.mic.McBoysBridge")?;
            let b = env
                .call_static_method(
                    class,
                    method,
                    "(Landroid/content/Context;)Z",
                    &[JValue::Object(activity)],
                )
                .and_then(|v| v.z())
                .map_err(|e| e.to_string())?;
            Ok(b)
        })
    }
}

pub fn set_overlay_enabled(enabled: bool, state_json: &str) -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        if enabled {
            android_jni::call_void_str("startOverlay", Some(state_json))
        } else {
            android_jni::call_void_str("stopOverlay", None)
        }
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (enabled, state_json);
        Ok(())
    }
}

pub fn sync_overlay_state(state_json: &str) -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        android_jni::call_void_str("syncOverlayState", Some(state_json))
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = state_json;
        Ok(())
    }
}

pub fn update_overlay_telemetry(in_peak: f32, out_peak: f32, is_live: bool) -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        android_jni::call_telemetry(in_peak, out_peak, is_live)
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (in_peak, out_peak, is_live);
        Ok(())
    }
}

pub fn open_discord_webview(payload_json: &str) -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        android_jni::call_void_str("openDiscordWebView", Some(payload_json))
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = payload_json;
        Ok(())
    }
}

pub fn push_discord_params(payload_json: &str) -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        android_jni::call_void_str("pushDiscordParams", Some(payload_json))
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = payload_json;
        Ok(())
    }
}

pub fn request_android_permissions(want_overlay: bool) -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        android_jni::call_void_bool("requestPermissions", want_overlay)
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = want_overlay;
        Ok(())
    }
}

pub fn open_app_settings() -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        android_jni::call_void_str("openAppSettings", None)
    }
    #[cfg(not(target_os = "android"))]
    {
        Ok(())
    }
}

pub fn register_noisy_receiver() -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        android_jni::call_void_str("registerNoisyReceiver", None)
    }
    #[cfg(not(target_os = "android"))]
    {
        Ok(())
    }
}

pub fn has_headset_output() -> bool {
    #[cfg(target_os = "android")]
    {
        android_jni::call_bool("hasHeadsetOutput").unwrap_or(false)
    }
    #[cfg(not(target_os = "android"))]
    {
        true
    }
}

pub fn list_android_inputs() -> Vec<String> {
    #[cfg(target_os = "android")]
    {
        if let Ok(raw) = android_jni::call_str("listInputDevices") {
            if let Ok(v) = serde_json::from_str::<Vec<String>>(&raw) {
                if !v.is_empty() {
                    return v;
                }
            }
        }
        vec!["Built-in Mic (Default)".to_string()]
    }
    #[cfg(not(target_os = "android"))]
    {
        Vec::new()
    }
}

pub fn get_diagnostics_json() -> String {
    #[cfg(target_os = "android")]
    {
        android_jni::call_str("getDiagnosticsJson").unwrap_or_else(|e| {
            serde_json::json!({ "last_error": e }).to_string()
        })
    }
    #[cfg(not(target_os = "android"))]
    {
        serde_json::json!({
            "record_audio_granted": true,
            "post_notifications_granted": true,
            "overlay_granted": false,
            "fgs_running": false,
            "webview_version": "desktop-preview",
            "hook_injected": false,
            "gum_count": 0,
            "audio_ctx_state": "desktop",
            "wasm_ready": false,
            "worklet_ready": false,
            "input_rms": 0.0,
            "output_rms": 0.0,
            "last_error": "",
            "checkpoints": {},
            "logs": ["Running on desktop target"]
        })
        .to_string()
    }
}

pub fn open_selftest_webview(payload_json: &str) -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        android_jni::call_void_str("openSelfTestWebView", Some(payload_json))
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = payload_json;
        Ok(())
    }
}

pub fn set_wifi_lock(enable: bool) -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        android_jni::call_void_bool("setWifiLock", enable)
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = enable;
        Ok(())
    }
}

pub fn set_bt_mic_bypass(enable: bool) -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        android_jni::call_void_bool("setCommunicationBluetoothBypass", enable)
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = enable;
        Ok(())
    }
}

pub fn get_active_input_route() -> String {
    #[cfg(target_os = "android")]
    {
        android_jni::call_str("getActiveInputDeviceName").unwrap_or_else(|_| "Unknown".to_string())
    }
    #[cfg(not(target_os = "android"))]
    {
        "Desktop Soundcard".to_string()
    }
}

pub fn log_native_line(msg: &str) {
    #[cfg(target_os = "android")]
    {
        let _ = android_jni::call_void_str("logNativeLine", Some(msg));
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = msg;
    }
}
