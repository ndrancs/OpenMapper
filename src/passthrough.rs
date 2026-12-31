use anyhow::Result;
use evdev::{uinput::VirtualDevice, AttributeSet, BusType, EventType, InputEvent, InputId, KeyCode};

pub struct PassthroughKeyboard {
    device: VirtualDevice,
}

impl PassthroughKeyboard {
    pub fn new() -> Result<Self> {
        let mut keys = AttributeSet::new();
        for code in 1u16..=248 {
            keys.insert(KeyCode(code));
        }
        let device = VirtualDevice::builder()?
            .name("RootMapper Passthrough Keyboard")
            .input_id(InputId::new(BusType::BUS_VIRTUAL, 0x1337, 0x0003, 1))
            .with_keys(&keys)?
            .build()?;
        Ok(Self { device })
    }

    pub fn send_key(&mut self, code: KeyCode, pressed: bool) -> Result<()> {
        if code.0 == 0 || code.0 > 248 {
            return Ok(());
        }
        let ev = [InputEvent::new(EventType::KEY.0, code.0, if pressed { 1 } else { 0 })];
        self.device.emit(&ev)?;
        Ok(())
    }
}
