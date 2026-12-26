use anyhow::Result;
use evdev::{
    uinput::VirtualDevice, AttributeSet, BusType, EventType, InputEvent, InputId, KeyCode,
    RelativeAxisCode,
};

pub struct VirtualCursor {
    device: VirtualDevice,
}

impl VirtualCursor {
    pub fn new() -> Result<Self> {
        let mut keys = AttributeSet::new();
        keys.insert(KeyCode::BTN_LEFT);
        keys.insert(KeyCode::BTN_RIGHT);
        keys.insert(KeyCode::BTN_MIDDLE);

        let mut rel = AttributeSet::new();
        rel.insert(RelativeAxisCode::REL_X);
        rel.insert(RelativeAxisCode::REL_Y);
        rel.insert(RelativeAxisCode::REL_WHEEL);

        let device = VirtualDevice::builder()?
            .name("RootMapper Virtual Mouse")
            .input_id(InputId::new(BusType::BUS_USB, 0x1337, 0x0002, 1))
            .with_keys(&keys)?
            .with_relative_axes(&rel)?
            .build()?;

        Ok(Self { device })
    }

    pub fn move_rel(&mut self, dx: i32, dy: i32) -> Result<()> {
        if dx == 0 && dy == 0 {
            return Ok(());
        }
        let mut evs = Vec::with_capacity(2);
        if dx != 0 {
            evs.push(InputEvent::new(EventType::RELATIVE.0, RelativeAxisCode::REL_X.0, dx));
        }
        if dy != 0 {
            evs.push(InputEvent::new(EventType::RELATIVE.0, RelativeAxisCode::REL_Y.0, dy));
        }
        self.device.emit(&evs)?;
        Ok(())
    }

    pub fn scroll(&mut self, delta: i32) -> Result<()> {
        if delta == 0 {
            return Ok(());
        }
        let ev = [InputEvent::new(EventType::RELATIVE.0, RelativeAxisCode::REL_WHEEL.0, delta)];
        self.device.emit(&ev)?;
        Ok(())
    }

    pub fn button(&mut self, btn: KeyCode, pressed: bool) -> Result<()> {
        let ev = [InputEvent::new(EventType::KEY.0, btn.0, if pressed { 1 } else { 0 })];
        self.device.emit(&ev)?;
        Ok(())
    }
}
