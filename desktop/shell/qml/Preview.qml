import QtQuick
import "."

// The header screen (design turn 54b): pictures of the app the pointer has rested on, one fading
// into the next. Only an app without pictures shows its icon. Pictures are 16:9; they are loaded
// on rest and unloaded once the screen has faded out.
Item {
    id: stage
    property var app              // {id, category, icon}: the app under the pointer
    property bool live: false     // the pointer has rested on it
    property real show: 1         // 0 → 1 as the screen fades in
    readonly property var rgb: Theme.categoryRgb[app ? app.category : ""] || Theme.categoryRgb.system
    readonly property var previews: desktop.catalog.reduce((m, a) => { m[a.id] = a.previews; return m }, ({}))

    width: Math.round(height * 16 / 9)
    opacity: show

    onLiveChanged: {
        if (!live) { hold.stop(); return }
        if (app && app.id !== shot.owner) shot.start()
        else if (!fade.running && shot.pictures.length > 1) hold.restart()
    }
    onShowChanged: if (show === 0 && !live) shot.clear()      // the screen is gone
    Timer { id: hold; interval: 3500; onTriggered: shot.fetch(shot.next + 1) }     // how long a picture stays
    // a fade's length: the first picture rides the screen's own fade, so it only has to be there;
    // the icon, when a picture fails; one picture into the same app's next
    readonly property int arriveMs: 150
    readonly property int switchMs: 500
    readonly property int nextMs: 1200
    NumberAnimation {
        id: fade
        target: shot; property: "mix"; from: 0; to: 1; easing.type: Easing.InOutQuad
        onFinished: { shot.below = null; if (stage.live && shot.pictures.length > 1) hold.restart() }
    }

    Rectangle {
        id: screen
        anchors.fill: parent
        radius: 10
        color: "#171b21"

        Image {
            anchors.centerIn: parent
            width: Math.round(screen.height * .47); height: width; sourceSize: Qt.size(width, height)
            fillMode: Image.PreserveAspectFit
            source: shot.face
            opacity: shot.pictures.length === 0 ? 1 : 0
            Behavior on opacity { NumberAnimation { duration: stage.switchMs } }
        }

        // a Canvas, since the software backend cannot clip an Image to the rounded screen and a
        // painter can. Every turn fades from what is on it right now.
        Canvas {
            id: shot
            anchors.fill: parent
            property string owner: ""     // the app it shows
            property var pictures: []
            property var held: []         // asked of the loader, to be unloaded
            property int next: 0          // the one on its way
            property var below: null      // the canvas as it was when the turn began
            property string above: ""     // the picture coming up; none = the bare screen, or the icon
            property real mix: 1          // 0 → 1: `above` over `below`
            property string face: ""      // the icon of the last app without pictures
            onMixChanged: requestPaint()

            function start() {
                owner = stage.app.id
                pictures = stage.previews[owner] || []
                next = 0; hold.stop()
                held = held.filter(url => pictures.indexOf(url) >= 0 || (unloadImage(url), false))
                if (pictures.length > 0) fetch(0)
                else noPictures()
            }
            function noPictures() { pictures = []; face = stage.app.icon; turn("", stage.switchMs) }
            function clear() {
                hold.stop(); fade.stop()
                held.forEach(url => unloadImage(url))
                held = []; pictures = []; owner = ""; face = ""
                below = null; above = ""; mix = 1
                requestPaint()
            }
            function fetch(i) {
                next = i % pictures.length
                const url = pictures[next]
                if (held.indexOf(url) < 0) { held.push(url); loadImage(url, Qt.size(width, height)) }
                landed()       // also straight after asking: one Qt still has cached lands without a signal
            }
            function landed() {
                const url = pictures[next]
                if (url === undefined || url === above) return
                if (isImageError(url)) noPictures()
                else if (isImageLoaded(url)) turn(url, pictures.indexOf(above) >= 0 ? stage.nextMs
                                                     : stage.show < 1 ? stage.arriveMs : stage.switchMs)
            }
            // only a canvas with something up is read back: one cleared while hidden still holds
            // its old pixels until it is next painted
            function turn(url, ms) {
                const up = above !== "" || below !== null
                if (!up && url === "") return
                below = up ? getContext("2d").getImageData(0, 0, width, height) : null
                above = url
                fade.duration = ms; fade.restart()
            }
            onImageLoaded: landed()

            onPaint: {
                const ctx = getContext("2d")
                ctx.clearRect(0, 0, width, height)
                ctx.save()
                ctx.beginPath()
                ctx.roundedRect(0, 0, width, height, screen.radius, screen.radius)
                ctx.clip()
                if (below) {
                    ctx.globalAlpha = above === "" ? 1 - mix : 1
                    ctx.drawImage(below, 0, 0)
                }
                if (above !== "") {
                    ctx.globalAlpha = mix
                    ctx.drawImage(above, 0, 0, width, height)
                }
                ctx.restore()
            }
        }
        Rectangle {
            anchors { fill: parent; margins: -1.5 }
            radius: screen.radius + 1.5
            color: "transparent"
            border { width: 1.5; color: Theme.tint(stage.rgb, .3) }
            Behavior on border.color { ColorAnimation { duration: 200 } }
        }
    }
}
