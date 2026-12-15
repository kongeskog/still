//! User-facing text the core writes into conversations, in the language of the platform.
//!
//! Some of it is stored (a message without text, an event line, a list preview), so it cannot be
//! translated on display: "Photo" may equally be what someone typed. The platform therefore hands
//! over its translations up front; until it does, the English defaults apply.

use std::fmt::Display;
use std::sync::{Arc, PoisonError, RwLock};

macro_rules! labels {
    ($($(#[$doc:meta])* $name:ident = $english:literal,)+) => {
        /// Fields marked as templates contain one `{}`.
        #[derive(Debug, Clone, PartialEq, Eq)]
        pub struct Labels {
            $($(#[$doc])* pub $name: String,)+
        }

        impl Default for Labels {
            fn default() -> Self {
                Self { $($name: $english.to_owned(),)+ }
            }
        }
    };
}

labels! {
    unnamed_group = "Group",
    note_to_self = "Note to Self",
    unknown_contact = "Unknown contact",
    unknown = "Unknown",
    /// The user as the author of a quoted message.
    you = "You",
    /// The user as the target of a mention ("@you").
    mention_you = "you",
    /// An unknown person as the target of a mention ("@someone").
    mention_someone = "someone",
    photo = "Photo",
    voice_note = "Voice note",
    file = "File",
    attachment = "Attachment",
    sticker = "Sticker",
    contact = "Contact",
    payment = "Payment",
    badge = "Badge",
    view_once = "View-once media",
    view_once_unsupported = "View-once media. Open it in Signal.",
    poll = "Poll",
    poll_unsupported = "Poll. Open it in Signal.",
    /// Template: the question.
    poll_question = "Poll: {}",
    /// Template: the question.
    poll_ended = "Poll ended: {}",
    voice_call = "Voice call",
    video_call = "Video call",
    group_updated = "Group updated",
    group_call_started = "Group call started",
    left_group = "You left the group",
    timer_off = "Disappearing messages turned off",
    /// Template: a duration.
    timer_set = "Disappearing messages set to {}",
    /// Template: a number, like the other durations.
    weeks = "{} wk",
    days = "{} d",
    hours = "{} h",
    minutes = "{} min",
    seconds = "{} s",
    history_waiting = "Waiting for Signal to send history…",
    history_downloading = "Downloading history…",
    history_reading = "Reading history…",
    /// Template: the number of messages so far.
    history_progress = "Reading history… {} messages",
}

impl Labels {
    pub fn duration(&self, seconds: u32) -> String {
        let (template, size) = if seconds.is_multiple_of(604_800) {
            (&self.weeks, 604_800)
        } else if seconds.is_multiple_of(86_400) {
            (&self.days, 86_400)
        } else if seconds.is_multiple_of(3_600) {
            (&self.hours, 3_600)
        } else if seconds.is_multiple_of(60) {
            (&self.minutes, 60)
        } else {
            (&self.seconds, 1)
        };
        fill(template, seconds / size)
    }
}

/// Puts `value` in place of the `{}` in `template`.
pub fn fill(template: &str, value: impl Display) -> String {
    template.replacen("{}", &value.to_string(), 1)
}

/// The current [`Labels`], replaced as a whole when the phone's language changes.
#[derive(Debug, Default)]
pub struct SharedLabels(RwLock<Arc<Labels>>);

impl SharedLabels {
    pub fn get(&self) -> Arc<Labels> {
        Arc::clone(&self.0.read().unwrap_or_else(PoisonError::into_inner))
    }

    pub fn set(&self, labels: Labels) {
        *self.0.write().unwrap_or_else(PoisonError::into_inner) = Arc::new(labels);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn durations_use_the_largest_whole_unit() {
        let labels = Labels {
            weeks: "{} Wo.".into(),
            ..Default::default()
        };
        assert_eq!(labels.duration(1_209_600), "2 Wo.");
        assert_eq!(labels.duration(86_400), "1 d");
        assert_eq!(labels.duration(5_400), "90 min");
        assert_eq!(labels.duration(45), "45 s");
    }
}
