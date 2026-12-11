import QtQuick
import QtQuick.Window
import "."

// UjimaOS launcher (design turns 47a + 54b): the identity line and the hint under it, which name the
// app under the pointer instead, the screen that shows its pictures once the pointer rests on it,
// and the category grid. JUST the launcher — the top bar and dock are their own windows, this one fills
// the band i3 keeps between them. The grid is built ONCE from the catalog; the identity line and the
// open-state come live from ujimad's streams; the header follows the pointer (Hover.app) over the
// launcher's own tiles.
Window {
    id: win
    visible: true
    width: 1280; height: 684
    color: Theme.bg
    title: "Launcher"
    readonly property bool revealed: home.revealed    // the boot cover reveals the desktop after this

    // the SAME desktop background as the X root (wall.png), shifted up by the top bar so it lines
    // up exactly with the root behind the transparent top bar and on empty workspaces. Opaque —
    // correct text AA, and none of the see-through hover-repaint artefact the web view had.
    // Fetched once the tier has answered: the shell's unit can start before ujimad listens.
    Image {
        source: desktop.hasCatalog ? desktop.wall : ""
        x: 0; y: -Theme.barTop
        width: win.width; height: win.height + Theme.barTop + Theme.barBottom
        fillMode: Image.Stretch
        asynchronous: true
    }

    // hidden until the catalog + all its icons are painted, so a cold boot fades the finished
    // panel in instead of popping icons in one by one. The 2 s guard: a stalled icon can never
    // leave the panel stuck hidden.
    Item {
        id: home
        anchors.fill: parent
        opacity: 0
        Behavior on opacity { NumberAnimation { duration: 300 } }

        property int pending: 0          // tiles whose icon is still on its way
        property bool revealed: false
        function reveal() { revealed = true; opacity = 1 }
        function settle() { if (desktop.hasCatalog && pending === 0) reveal() }
        onPendingChanged: settle()
        Connections { target: desktop; function onCatalogChanged() { Qt.callLater(home.settle) } }
        Timer { running: true; interval: 2000; onTriggered: home.reveal() }

        // the mock's small-screen steps
        readonly property bool small: win.width <= 700 || win.height <= 600

        // the catalog folded into the categories, in display order; empty ones vanish
        readonly property var cats: Theme.categories
            .map(c => Object.assign({}, c, { apps: desktop.catalog.filter(a => a.category === c.key) }))
            .filter(c => c.apps.length > 0)

        // the app under the pointer names the header at once (`over`, held through the gap between
        // two tiles); its pictures come where the description is once the pointer has rested on
        // it (`settled`), and the description tucks up small under the name. It stays there
        // (`tucked`) until the pointer leaves the tiles, so it moves once, not at every app.
        property var over: null
        property bool hovering: false
        property bool settled: false
        readonly property var overRgb: Theme.categoryRgb[over ? over.category : ""] || Theme.categoryRgb.system
        Connections {
            target: Hover
            function onAppChanged() {
                const app = Hover.app
                if (!app) { rest.stop(); leave.restart(); return }
                leave.stop()
                if (!home.over || home.over.id !== app.id) home.settled = false
                home.over = app; home.hovering = true
                if (!home.settled) rest.restart()
            }
        }
        Timer { id: rest; interval: 800; onTriggered: home.settled = true }
        Timer { id: leave; interval: 250; onTriggered: { home.hovering = false; home.settled = false } }

        property real named: 0                      // the words: quick in, eased out
        onHoveringChanged: {
            naming.stop(); naming.to = hovering ? 1 : 0; naming.duration = hovering ? 140 : 320
            naming.easing.type = hovering ? Easing.Linear : Easing.InOutSine; naming.start()
        }
        NumberAnimation { id: naming; target: home; property: "named" }
        property real show: 0                       // the screen: slow in, quick out at another app
        readonly property bool screened: settled && stage.fits && stage.pictured
        onScreenedChanged: {
            showing.stop(); showing.to = screened ? 1 : 0
            showing.duration = screened ? 520 : hovering ? 180 : 320      // out with the words on a leave
            showing.start()
            if (screened) tucked = true
        }
        NumberAnimation { id: showing; target: home; property: "show"; easing.type: Easing.InOutSine }
        property bool tucked: false
        property real tuck: 0
        onTuckedChanged: { tucking.to = tucked ? 1 : 0; tucking.restart() }
        onNamedChanged: if (named === 0) { tucked = false; tucking.stop(); tuck = 0 }
        NumberAnimation { id: tucking; target: home; property: "tuck"; duration: 320; easing.type: Easing.OutCubic }

        // identity: the machine's display name from the settings plane, its serial tail beside it
        // (absent off-Pi — the field just stays empty); the app's name takes its place
        FontMetrics { id: big; font.family: Theme.font; font.weight: Font.Bold; font.pixelSize: home.small ? 38 : 44 }
        Row {
            id: ident
            readonly property real restY: win.height <= 600 ? 14 : 22
            anchors.horizontalCenter: parent.horizontalCenter
            y: restY
            spacing: 13
            opacity: 1 - home.named
            Image { source: "monitor-dot.svg"; width: 30; height: 30; sourceSize: Qt.size(30, 30)
                    anchors.verticalCenter: parent.verticalCenter }
            Text { id: machine; text: desktop.name !== "" ? desktop.name : "—"; color: Theme.text
                   font.pixelSize: big.font.pixelSize; font.weight: Font.Bold
                   font.letterSpacing: -.6; font.family: Theme.font }
            Text { text: desktop.serialTail; color: Theme.dim; anchors.baseline: machine.baseline
                   font.pixelSize: 15; font.weight: Font.DemiBold; font.letterSpacing: .5; font.family: Theme.font }
        }
        Text {
            anchors { horizontalCenter: parent.horizontalCenter; verticalCenter: ident.verticalCenter }
            width: Math.min(implicitWidth, home.width - 80); elide: Text.ElideRight
            text: home.over ? home.over.label : ""
            color: Theme.tint(home.overRgb, 1)
            opacity: home.named
            font.pixelSize: big.font.pixelSize; font.weight: Font.Bold; font.letterSpacing: -.6; font.family: Theme.font
        }

        Item {
            id: band
            anchors { left: parent.left; right: parent.right }
            y: ident.restY + big.height + (home.small ? 24 : 42)
            height: 40
            Text {
                anchors.centerIn: parent
                text: "Pick an app to begin"; color: Theme.faint
                font.pixelSize: home.small ? 16 : 18; font.family: Theme.font
                opacity: Math.max(0, 1 - home.named / .35)      // back last: the screen fades out where it sits
            }
            Text {
                readonly property real low: (band.height - height) / 2
                readonly property real high: (ident.y + ident.height + stage.y) / 2 - band.y - height / 2
                anchors.horizontalCenter: parent.horizontalCenter
                y: Math.round(low + (high - low) * home.tuck)
                scale: 1 - .2 * home.tuck
                width: Math.min(implicitWidth, parent.width - 80); elide: Text.ElideRight
                text: home.over && home.over.description ? home.over.description : ""
                color: Theme.dim
                font.pixelSize: home.small ? 16 : 20; font.family: Theme.font
                opacity: home.named
            }
        }

        // the screen, where the description was, as large as the room above the grid allows; a
        // display without the room, or an app without pictures, keeps the description where it is
        Preview {
            id: stage
            readonly property bool fits: height >= 90
            anchors.horizontalCenter: parent.horizontalCenter
            y: band.y + 8
            height: Math.max(0, Math.min(150, Math.round(gridBox.y + grid.y - y - 24)))
            visible: fits
            app: home.over
            live: home.screened
            show: home.show
            onPicturedChanged: if (!pictured) home.tucked = false
        }

        // the category grid, centred in the free space under the band
        Item {
            id: gridBox
            anchors { top: band.bottom; left: parent.left; right: parent.right; bottom: parent.bottom
                      topMargin: 10; bottomMargin: 16; leftMargin: 40; rightMargin: 40 }
            Grid {
                id: grid
                anchors.centerIn: parent
                columns: win.width <= 700 ? 1 : win.width <= 1040 ? 2 : 3
                columnSpacing: win.width <= 1040 ? 60 : 70
                rowSpacing: win.width <= 1040 ? 34 : 38
                verticalItemAlignment: Grid.AlignTop
                Repeater { model: home.cats; delegate: Category { required property var modelData; group: modelData } }
            }
        }
    }
}
