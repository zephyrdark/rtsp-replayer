# RTSP replayer: design document

Describes the Java version (`RtspReplayer.java`, Java 17, standard library only), as of 31 December 2026.

The diagrams are PlantUML. They are embedded below as `plantuml` code blocks, and each is also a separate `.wsd` file in this folder.

## 1. Purpose and constraints

The replayer stands in for a camera when validating license plate recognition (ALPR) software. The software reads an RTSP address and cannot tell whether a camera or this program is behind it.

It has three functions:

| Function | Command | Input | Output |
|---|---|---|---|
| Record | `record` | An RTSP camera | MP4 files |
| Replay | `serve` | An MP4 file or a folder of them | A looping RTSP stream |
| Simulate | `simulate` | A folder of car pictures | A looping RTSP stream of cars driving towards the camera |

Constraints that shaped the design:

- It runs on Windows with JDK 17 already installed, and needs no other library, FFmpeg or media server.
- It is one `.jar`, or one source file that Java can run directly.
- Existing options and stream addresses keep working when features are added.

## 2. Use cases

```plantuml
@startuml 01-use-cases
left to right direction
actor "Tester" as T
actor "IP camera" as C
actor "ALPR software" as A
rectangle "RTSP replayer" {
  usecase "Record a camera" as R
  usecase "Limit recording size\n(split, delete oldest)" as L
  usecase "Replay recordings\non a loop" as P
  usecase "Simulate cars\nfrom pictures" as S
  usecase "Imitate a camera's\naddress path" as I
}
T --> R
T --> P
T --> S
R --> C : reads video
L ..> R : <<extend>>
I ..> P : <<extend>>
I ..> S : <<extend>>
P --> A : streams video
S --> A : streams video
@enduml
```

## 3. Components

The main design decision is that **Simulate does not have its own streaming path**. It turns each picture into an ordinary MP4 clip, then hands the folder to the same server that replays recordings.

```plantuml
@startuml 02-components
skinparam componentStyle uml2
actor Tester
package "rtsp-replayer.jar" {
  [Window / command line] as UI
  [Recorder] as REC
  [Simulator] as SIM
  [Encoder (H.264)] as ENC
  [Mp4Writer] as MP4
  [Server and Session] as SRV
  [Clip (MP4 reader)] as CLIP
}
cloud "IP camera" as CAM
folder "Recordings (MP4)" as FILES
folder "Car pictures" as PICS
folder "Simulated clips (MP4)" as TEMP
node "ALPR software" as ALPR

Tester --> UI
UI --> REC
UI --> SRV
UI --> SIM
REC --> CAM : RTSP over TCP
REC --> MP4
SIM --> PICS : reads
SIM --> ENC : frames
SIM --> MP4 : encoded frames
SIM --> SRV : starts
MP4 --> FILES : record
MP4 --> TEMP : simulate
SRV --> CLIP
CLIP --> FILES
CLIP --> TEMP
ALPR --> SRV : RTSP over TCP or UDP
@enduml
```

| Component | Responsibility |
|---|---|
| Window / command line | Reads settings, starts and stops the functions |
| Recorder | Reads the camera, splits files, reconnects, deletes old recordings if asked |
| Simulator | Turns pictures into moving-car clips with plate text |
| Encoder | Compresses frames to H.264 |
| Mp4Writer | Writes MP4 files that survive a power loss |
| Clip | Reads MP4 files, including ones that were cut off |
| Server and Session | Answers RTSP clients and paces the video |

## 4. Classes

All classes are nested in `RtspReplayer`, so the source stays one file. Only the main members are shown.

```plantuml
@startuml 03-classes
hide empty members
class RtspReplayer {
  +main(args)
  ~command(args, stop)
}
class Window {
  ~show()
}
class Recorder {
  segment, limit, maxFile, keep
  ~record()
  -run()
  -frame()
  -prune()
}
class Camera {
  ~connect()
  ~call(method, uri)
}
class Depacketizer {
  ~push(packet)
}
class Simulator {
  move, grow : boolean
  seconds, startSize, endSize
  textFrom, text, style
  plateUp, plateWidth
  ~serve()
  -render() : Path
  -clip(picture, plate, target)
  -plate(image, text)
}
class Encoder {
  sps, pps
  ~encode(rgb, key) : NAL unit
}
class Mp4Writer {
  ~write(frame, time, key)
  ~close()
}
class Server {
  port, lan, alias
  ~clips(name) : List<Clip>
  ~serve()
}
class Session {
  -handle(method, url)
  -stream()
}
class Clip {
  name, duration
  samples : List<Sample>
}
class Params {
  ~fmtp()
}
enum Codec {
  H264
  H265
}
class Stop {
  ~now()
}

RtspReplayer ..> Window
RtspReplayer ..> Recorder
RtspReplayer ..> Server
RtspReplayer ..> Simulator
Window ..> Recorder
Window ..> Server
Window ..> Simulator
Recorder ..> Camera
Recorder ..> Depacketizer
Recorder o-- Mp4Writer
Simulator ..> Encoder
Simulator ..> Mp4Writer
Simulator ..> Server
Server "1" ..> "*" Session
Session --> "1..*" Clip
Mp4Writer --> Params
Clip --> Params
Params --> Codec
Recorder --> Stop
Server --> Stop
@enduml
```

## 5. Simulating cars

### 5.1 Preparing and streaming

```plantuml
@startuml 04-activity-simulate
start
:Check the options;
if (Valid?) then (no)
  :Show the error;
  stop
endif
:List the pictures in name order;
if (Any .jpg, .png, .bmp or .gif?) then (no)
  :Show the error;
  stop
endif
if (-out given?) then (yes)
  if (Folder new or empty?) then (no)
    :Show the error;
    stop
  endif
  :Use that folder;
else (no)
  :Create a temporary folder;
endif
partition "For each picture, up to 4 at once" {
  :Read the picture and turn it upright;
  if (Readable?) then (yes)
    :Choose the plate text;
    :Draw the plate on the picture;
    :Make the clip (see 5.2);
  else (no)
    :Log and skip it;
  endif
}
if (At least one clip?) then (no)
  :Show the error;
else (yes)
  :Serve the folder on a loop until stopped;
endif
if (Temporary folder?) then (yes)
  :Delete it;
endif
stop
@enduml
```

### 5.2 Making one clip

```plantuml
@startuml 05-activity-clip
start
:Draw the plain road once;
:Scale the car to its largest size,
then make half sizes for clean shrinking;
while (More frames?) is (yes)
  :Copy the road;
  if (Within the car's time in view?) then (yes)
    if (Grow?) then (on)
      :Width goes from start size to end size;
    else (off)
      :Width stays at end size;
    endif
    if (Move?) then (on)
      :Goes from above the top edge
      to below the bottom edge;
    else (off)
      :Stays centred;
    endif
    :Draw the car, centred left to right;
  else (no)
    :Leave the road empty
    (half a second at each end);
  endif
  :Encode the frame
  (keyframe every 2 seconds);
  :Add it to the MP4 file;
endwhile (no)
:Close the MP4 file;
stop
@enduml
```

**Motion.** For a car approaching at constant speed, apparent size is proportional to 1/distance. With `t` running from 0 to 1 and `r = end size / start size`:

```
u     = t / (r - (r - 1) * t)
width = start + (end - start) * u
top   = -startHeight + (videoHeight + startHeight) * u      (when moving)
```

The car therefore appears to speed up as it gets closer. With `-grow off`, `r` is 1 and it moves at a steady rate.

The end size is reduced if needed so that a tall picture is never higher than 95% of the video.

### 5.3 Choosing the plate text

```plantuml
@startuml 06-activity-plate-text
start
if (-text-from given?) then (yes)
  :Use that source;
elseif (-text given?) then (yes)
  :Source is "input";
else (no)
  :Source is "default";
endif
if (Source?) then (default)
  :ABC1234;
elseif (input) then (input)
  :The -text string,
  the same on every picture;
elseif (filename) then (filename)
  :The picture's file name
  without its extension;
else (none)
  :No plate is drawn;
  stop
endif
:Place the plate at the bottom middle,
-plate-up pixels above the bottom edge;
:Widen the plate for long text, up to 96% of
the picture, then narrow the letters;
stop
@enduml
```

`-plate-up` counts pixels of the original picture, after a phone photo has been turned upright. It measures from the picture's bottom edge to the plate's bottom edge. Without it, the offset is 6% of the picture's height. The plate is drawn onto the car before scaling, so it always moves and grows with the car.

### 5.4 Sequence

```plantuml
@startuml 07-sequence-simulate
actor Tester
participant "Window or\ncommand line" as UI
participant Simulator as SIM
participant Encoder as ENC
participant Mp4Writer as MP4
participant Server as SRV
participant Session as SES
participant "ALPR software" as A

Tester -> UI : simulate, pictures, options
UI -> SIM : serve()
activate SIM
loop each picture
  SIM -> SIM : read, draw plate
  SIM -> MP4 : create file
  loop each frame
    SIM -> SIM : draw road and car
    SIM -> ENC : encode(pixels, key)
    ENC --> SIM : H.264 frame
    SIM -> MP4 : write(frame)
  end
  SIM -> MP4 : close()
end
SIM -> SRV : serve(folder)
activate SRV
SRV --> Tester : log the stream addresses
A -> SRV : connect
SRV -> SES : new session
SES -> A : video, on a loop (see 6)
Tester -> UI : Stop
UI -> SRV : close sockets
deactivate SRV
SIM -> SIM : delete the temporary clips
deactivate SIM
@enduml
```

## 6. Replaying over RTSP

```plantuml
@startuml 08-sequence-replay
participant "ALPR software" as A
participant Server as SRV
participant Session as SES
participant "Clip" as CLIP
database "MP4 files" as F

A -> SRV : TCP connect (default port 8554)
SRV -> SES : new thread
A -> SES : OPTIONS
SES --> A : 200 OK
A -> SES : DESCRIBE rtsp://host:8554/all
SES -> SRV : clips("all")
SRV -> CLIP : open each file
CLIP -> F : read index
SRV --> SES : playable clips, in name order
alt nothing matches the address
  SES --> A : 404 Not Found
else
  SES --> A : 200 OK, stream description
  A -> SES : SETUP (TCP or UDP)
  SES --> A : 200 OK, session id
  A -> SES : PLAY
  SES --> A : 200 OK
  loop until the client leaves
    loop each clip, each frame
      SES -> F : read frame
      SES -> SES : wait until the frame is due
      SES -> A : RTP packets
    end
  end
  A -> SES : TEARDOWN
  SES --> A : 200 OK
end
@enduml
```

- **Repeatable:** every connection starts from the first frame of the first clip, so two runs of the ALPR software see the same video.
- **Addresses:** `/all`, or the path set by `-path`, plays everything. `/<file name>` plays one clip. Anything after `?` is ignored.
- **One format per stream:** `/all` includes only clips in the same format (H.264 or H.265) as the first.
- **No login:** by default only the same PC can connect. `-lan` opens it to the network.

## 7. Recording a camera

### 7.1 Sequence

```plantuml
@startuml 09-sequence-record
actor Tester
participant Recorder as REC
participant Camera as CAM
participant "IP camera" as IP
participant Depacketizer as DP
participant Mp4Writer as MP4

Tester -> REC : record(address)
REC -> CAM : connect()
CAM -> IP : TCP connect
CAM -> IP : DESCRIBE
opt login needed
  IP --> CAM : 401 with challenge
  CAM -> IP : DESCRIBE with login
end
IP --> CAM : stream description
CAM -> IP : SETUP (over TCP)
IP --> CAM : 200 OK
CAM -> IP : PLAY
IP --> CAM : 200 OK
loop until stopped
  IP -> REC : RTP packet
  REC -> DP : push(packet)
  DP --> REC : complete video units
  REC -> MP4 : write(frame)
end
Tester -> REC : Stop
REC -> MP4 : close()
@enduml
```

The video is stored exactly as the camera sent it, without re-encoding.

### 7.2 Handling each frame

```plantuml
@startuml 10-activity-record-frame
start
:Complete frame received;
if (Camera's video settings changed?) then (yes)
  :Finish the current file;
endif
if (File open, keyframe, and time\nor size limit reached?) then (yes)
  :Finish the current file;
endif
if (No file open?) then (yes)
  if (Keyframe?) then (no)
    :Drop the frame;
    stop
  endif
  :Start rec_DATE_TIME.mp4;
endif
:Write the frame;
if (Keyframe and -keep is set?) then (yes)
  while (Total over the limit and\nan older rec_ file remains?) is (yes)
    :Delete the oldest;
  endwhile (no)
endif
stop
@enduml
```

### 7.3 Recorder states

```plantuml
@startuml 11-state-recorder
[*] --> Connecting
Connecting --> WaitingForKeyframe : stream started
WaitingForKeyframe --> Recording : keyframe
Recording --> Recording : new file at time or size limit
Connecting --> Retrying : connection problem
WaitingForKeyframe --> Retrying : connection problem
Recording --> Retrying : connection problem\n(file is finished first)
Retrying --> Connecting : after 1 s, doubling to 30 s
Connecting --> Failed : wrong login, wrong address\nor unsupported video
Recording --> Finished : Stop or -for time reached
Connecting --> Failed : Stop, nothing recorded
WaitingForKeyframe --> Failed : Stop, nothing recorded
Retrying --> Finished : Stop, something recorded
Finished --> [*]
Failed --> [*]
@enduml
```

While recording, the file is a fragmented MP4, so it stays playable if the PC loses power. A clean stop turns it into an ordinary MP4.

## 8. Threads and shutdown

| Thread | Purpose |
|---|---|
| main, or one per window button | Runs the function |
| Clip workers (up to 4) | Make simulated clips, one picture each |
| `client`, one per viewer | Reads RTSP requests |
| `player`, one per viewer | Sends video at the right pace |
| `log` | Prints messages, so a paused console cannot stall the video |

`Stop` holds every open socket. Stopping closes them, which ends any blocked read. Ctrl+C or closing the window waits up to 8 seconds for the current file to be finished.

## 9. Design decisions

| Decision | Reason | Cost |
|---|---|---|
| Make clips before streaming, not live | Every viewer gets identical, evenly paced video, whatever the PC's speed. All replay features work unchanged. | A wait at the start. Changed pictures or options need a restart. |
| Own H.264 encoder | Java has none built in, and extra libraries are ruled out | About 620 more lines. It is simple, so files are larger than a full encoder's. |
| Constrained Baseline profile | The simplest widely supported H.264 profile | Less compression |
| Fixed quality rather than fixed bitrate | Plate text stays equally sharp as the car moves | Bitrate varies with the picture |
| Plate drawn on the picture before scaling | Plate and car always move together | None significant |

## 10. Limits

- The simulation tests whether plates are found and read at different sizes and positions. It does not reproduce headlight glare, infrared reflection, motion blur, dirt, viewing angle or a camera's image processing.
- The road is a plain drawn background, and pictures without transparency appear as a moving rectangle.
- The plate uses the PC's standard bold sans-serif font, not a country's official plate font.
- There is no audio and no login on the stream.

## 11. Checks made on this version

These ran on Linux with Java 17. Windows and the Vector software have not been tested.

| Check | Result |
|---|---|
| FFmpeg decodes the encoder's output to exactly the expected pixels, at 3 sizes including random noise | Passed |
| 30 seconds of looped simulated video over TCP, and 9 seconds over UDP | No decoding errors |
| Text recognition (Tesseract) on the cropped plate, in every frame where it was fully in view | Read in 105 of 115 frames (`SGX1234A`) and 100 of 115 (`WVB 7788`) |
| Each combination of move and grow, each text source, and the pixel offset | Seen working in the video |
| Unreadable picture, sideways phone photo, transparent PNG | Skipped, turned upright, and blended |
| Recording the replayer's own H.264, H.265 and simulated streams | Frames compared (first 140) match the source |
| Window: Simulate, stream and close | Passed, and temporary files were removed |
