use anyhow::Result;
use evdev::{
    uinput::VirtualDevice, AbsInfo, AbsoluteAxisCode, AttributeSet, BusType, EventType,
    InputEvent, InputId, KeyCode, PropType, UinputAbsSetup,
};

const MAX_SLOTS: usize = 10;

#[derive(Clone, Copy, Default)]
struct SlotState {
    tracking_id: Option<i32>,
    reserved: bool,
    last_raw: Option<(i32, i32)>,
}

pub struct TouchScreen {
    device: VirtualDevice,
    slots: [SlotState; MAX_SLOTS],
    next_tracking_id: i32,
    pub width: i32,
    pub height: i32,
    pub orientation: u8,
}

impl TouchScreen {
    pub fn new(width: i32, height: i32) -> Result<Self> {
        let mut props = AttributeSet::new();
        props.insert(PropType::DIRECT);

        let mut keys = AttributeSet::new();
        keys.insert(KeyCode::BTN_TOUCH);

        let device = VirtualDevice::builder()?
            .name("RootMapper Virtual Touch")
            .input_id(InputId::new(BusType::BUS_VIRTUAL, 0x1337, 0x0001, 1))
            .with_properties(&props)?
            .with_keys(&keys)?
            .with_absolute_axis(&UinputAbsSetup::new(
                AbsoluteAxisCode::ABS_MT_SLOT,
                AbsInfo::new(0, 0, (MAX_SLOTS - 1) as i32, 0, 0, 0),
            ))?
            .with_absolute_axis(&UinputAbsSetup::new(
                AbsoluteAxisCode::ABS_MT_TRACKING_ID,
                AbsInfo::new(-1, -1, 65535, 0, 0, 0),
            ))?
            .with_absolute_axis(&UinputAbsSetup::new(
                AbsoluteAxisCode::ABS_MT_POSITION_X,
                AbsInfo::new(0, 0, width - 1, 0, 0, 0),
            ))?
            .with_absolute_axis(&UinputAbsSetup::new(
                AbsoluteAxisCode::ABS_MT_POSITION_Y,
                AbsInfo::new(0, 0, height - 1, 0, 0, 0),
            ))?
            .build()?;

        Ok(Self {
            device,
            slots: [SlotState::default(); MAX_SLOTS],
            next_tracking_id: 1,
            width,
            height,
            orientation: 0,
        })
    }

    pub fn alloc_slot(&mut self) -> Option<usize> {
        for i in 0..MAX_SLOTS {
            if !self.slots[i].reserved && self.slots[i].tracking_id.is_none() {
                self.slots[i].reserved = true;
                return Some(i);
            }
        }
        None
    }

    pub fn free_slot(&mut self, slot: usize) -> Result<()> {
        if slot < MAX_SLOTS {
            self.touch_up(slot)?;
            self.slots[slot].reserved = false;
        }
        Ok(())
    }

    pub fn screen_aspect(&self) -> (f32, f32) {
        if self.orientation == 1 || self.orientation == 3 {
            (self.height as f32, self.width as f32)
        } else {
            (self.width as f32, self.height as f32)
        }
    }

    fn norm_to_raw(&self, nx: f32, ny: f32) -> (i32, i32) {
        let nx = nx.clamp(0.0, 1.0);
        let ny = ny.clamp(0.0, 1.0);
        let wf = (self.width - 1) as f32;
        let hf = (self.height - 1) as f32;
        let (rx, ry) = match self.orientation {
            1 => ((1.0 - ny) * wf, nx * hf),
            2 => ((1.0 - nx) * wf, (1.0 - ny) * hf),
            3 => (ny * wf, (1.0 - nx) * hf),
            _ => (nx * wf, ny * hf),
        };
        (rx.round() as i32, ry.round() as i32)
    }

    fn active_count(&self) -> usize {
        self.slots.iter().filter(|s| s.tracking_id.is_some()).count()
    }

    pub fn touch_norm(&mut self, slot: usize, nx: f32, ny: f32) -> Result<()> {
        let (x, y) = self.norm_to_raw(nx, ny);
        self.touch_down_or_move(slot, x, y)
    }

    pub fn touch_down_or_move(&mut self, slot: usize, x: i32, y: i32) -> Result<()> {
        if slot >= MAX_SLOTS {
            return Ok(());
        }
        let x = x.clamp(0, self.width - 1);
        let y = y.clamp(0, self.height - 1);

        if self.slots[slot].tracking_id.is_some() && self.slots[slot].last_raw == Some((x, y)) {
            return Ok(());
        }

        let was_empty = self.active_count() == 0;
        let mut events = Vec::with_capacity(6);
        events.push(InputEvent::new(
            EventType::ABSOLUTE.0,
            AbsoluteAxisCode::ABS_MT_SLOT.0,
            slot as i32,
        ));

        if self.slots[slot].tracking_id.is_none() {
            let id = self.next_tracking_id;
            self.next_tracking_id = if self.next_tracking_id >= 65000 { 1 } else { self.next_tracking_id + 1 };
            self.slots[slot].tracking_id = Some(id);
            events.push(InputEvent::new(
                EventType::ABSOLUTE.0,
                AbsoluteAxisCode::ABS_MT_TRACKING_ID.0,
                id,
            ));
        }

        self.slots[slot].last_raw = Some((x, y));

        events.push(InputEvent::new(
            EventType::ABSOLUTE.0,
            AbsoluteAxisCode::ABS_MT_POSITION_X.0,
            x,
        ));
        events.push(InputEvent::new(
            EventType::ABSOLUTE.0,
            AbsoluteAxisCode::ABS_MT_POSITION_Y.0,
            y,
        ));

        if was_empty {
            events.push(InputEvent::new(EventType::KEY.0, KeyCode::BTN_TOUCH.0, 1));
        }

        self.device.emit(&events)?;
        Ok(())
    }

    pub fn touch_up(&mut self, slot: usize) -> Result<()> {
        if slot >= MAX_SLOTS || self.slots[slot].tracking_id.is_none() {
            return Ok(());
        }

        self.slots[slot].tracking_id = None;
        self.slots[slot].last_raw = None;
        let is_empty_now = self.active_count() == 0;

        let mut events = Vec::with_capacity(3);
        events.push(InputEvent::new(
            EventType::ABSOLUTE.0,
            AbsoluteAxisCode::ABS_MT_SLOT.0,
            slot as i32,
        ));
        events.push(InputEvent::new(
            EventType::ABSOLUTE.0,
            AbsoluteAxisCode::ABS_MT_TRACKING_ID.0,
            -1,
        ));
        if is_empty_now {
            events.push(InputEvent::new(EventType::KEY.0, KeyCode::BTN_TOUCH.0, 0));
        }

        self.device.emit(&events)?;
        Ok(())
    }

    pub fn release_all(&mut self) -> Result<()> {
        for s in 0..MAX_SLOTS {
            self.touch_up(s)?;
            self.slots[s].reserved = false;
        }
        Ok(())
    }
}
