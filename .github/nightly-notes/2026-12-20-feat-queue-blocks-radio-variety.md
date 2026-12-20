## Improved
- MusicBrain now learns from quick skips: the skipped song and its artist are eased down in future picks, and a full listen forgives the skip.
- Recommendations now weigh per-song taste, so a loved deep cut can outrank a filler track by the same artist.
- Radio can draw from related artists when it runs low, and Daily Mixes can group related artists even before they have been played together.
- Discovery now grades how close a new artist is to your taste, and genre and time-of-day context steer picks more gently.
- Artist wait is now strict: radio drops every candidate that would bring an artist back too soon instead of relaxing the wait to keep fifteen songs, and it refills from more pages while the reserve is short.

## Fixed
- Radio queues no longer keep repeated artists inside the configured wait (including back-to-back Los Bukis / Joan Sebastian); when no varied candidates remain, the queue stays shorter and refills again instead of repeating an artist.
