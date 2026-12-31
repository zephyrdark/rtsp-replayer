RTSP REPLAYER, JAVA VERSION (Java 17 or newer, no other libraries)

WINDOW
  Double-click rtsp-replayer.jar. If Windows does not open it with Java,
  use the command line below instead.

COMMAND LINE
  java -jar rtsp-replayer.jar record "rtsp://user:password@192.168.1.64/path"
      -out DIR        folder for recordings (default: recordings)
      -segment 10m    start a new file this often (0 = one file)
      -max-file 500MB also start a new file at this size (default: no limit)
      -keep 20GB      delete the oldest recordings beyond this total
                      (default: keep all)
      -for 30m        stop after this long (default: until Ctrl+C)
  java -jar rtsp-replayer.jar serve recordings
      -port 8554      RTSP port
      -path /a/b      address path to serve on (default: /all)
      -lan            let other computers connect (default: this PC only)

  Run "java -jar rtsp-replayer.jar" with no options to open the window.
  The source file also runs directly, without the .jar:
  java RtspReplayer.java serve recordings

ROLLING RECORDINGS
  -keep deletes files permanently. It only touches files in the recordings
  folder that still have their original rec_DATE_TIME.mp4 name, so rename a
  clip, or move it, to protect it. Use a separate folder for each camera.

SIMULATED CARS
  Streams a folder of front-facing car pictures as cars driving towards the
  camera, with text drawn on each one as a number plate.

  java -jar rtsp-replayer.jar simulate cars
      -move on|off    drive from top to bottom (default: on; off = centred)
      -grow on|off    grow from small to big (default: on; off = one size)
      -start-size 16  picture width at the start, in % of the video width
      -end-size 65    width at the end, and throughout with -grow off
      -seconds 6      time each car takes
      -text-from W    where the plate text comes from:
                        default   ABC1234
                        input     the -text string, on every picture
                        filename  each picture's file name, no extension
                        none      no plate
      -text "SGX 12"  the string to use (implies -text-from input)
      -plate-up 40    pixels from the bottom edge of the picture up to the
                      bottom of the plate, counted in the original picture
                      (default: 6% of the picture's height)
      -plate-width 28 plate width, in % of the picture width
      -plate-style S  white, black or yellow (default: white)
      -resolution 1920x1080   -fps 25
      -out DIR        keep the clips as MP4 files in this new, empty folder
      -port, -path and -lan work as for serve

  Pictures: .jpg, .png, .bmp or .gif. They play in name order, with a second
  of empty road between cars. PNG cut-outs with a transparent background look
  best; other pictures move as a rectangle. If the picture already shows a real
  plate, use -plate-up to cover it, or the reader may report both.
  The clips are made once at the start, a few seconds per picture. Stop and
  start again after changing the pictures or options.

IN THE PLATE READER, use one of these as the camera address, over TCP:
  rtsp://127.0.0.1:8554/all           every file, in name order, on a loop
  rtsp://127.0.0.1:8554/<file name>   one file on a loop (no extension;
                                      spaces become _)

IMITATING A CAMERA'S ADDRESS
  java -jar rtsp-replayer.jar serve recordings -port 554 -path /axis-media/media.amp
  then use: rtsp://127.0.0.1/axis-media/media.amp
  Anything after a ? in the address is accepted and ignored.

BUILD THE .JAR YOURSELF
  javac --release 17 -d classes RtspReplayer.java
  jar --create --file rtsp-replayer.jar --main-class RtspReplayer -C classes .

With -lan, anyone on the network can view the footage: there is no login.
