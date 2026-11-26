import QtQuick
import QtQuick.Window
import "."

// UjimaOS launcher (design turns 47a + 54b): the identity line and the hint under it, which give way
// to the header screen while the pointer is on an app, and the category grid. JUST the launcher — the
// top bar and dock are their own windows, this one fills the band i3 keeps between them. The grid is
// built ONCE from the catalog; the identity line and the open-state come live from ujimad's streams;
// the header follows the pointer (Hover.app), over the launcher and the dock alike.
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

        // the app under the pointer, held through the gap between two tiles so the header does
        // not flicker, and kept while the screen fades out
        property var last: null
        property bool hovering: false
        Connections {
            target: Hover
            function onAppChanged() {
                if (!Hover.app) { leave.restart(); return }
                leave.stop(); home.last = Hover.app; home.hovering = true
            }
        }
        Timer { id: leave; interval: 140; onTriggered: home.hovering = false }

        // 0 at rest, 1 with an app under the pointer: the header's two states and the way between
        property real t: hovering ? 1 : 0
        Behavior on t { NumberAnimation { duration: 320; easing.type: Easing.InOutCubic } }
        function between(a, b) { return a + (b - a) * t }
        property real grow: hovering ? 1 : 0      // the screen's own clock: it eases out
        Behavior on grow { NumberAnimation { duration: 320; easing.type: Easing.OutCubic } }

        // identity: the machine's display name from the settings plane, its serial tail beside it
        // (absent off-Pi — the field just stays empty). With an app under the pointer it glides
        // aside and shrinks to the small label above the app's name.
        FontMetrics { id: big; font.family: Theme.font; font.weight: Font.Bold; font.pixelSize: home.small ? 38 : 44 }
        Row {
            id: ident
            readonly property real restY: win.height <= 600 ? 14 : 22
            x: home.between((home.width - width) / 2, stage.x + stage.labelX)
            y: home.between(restY, stage.y + stage.labelY)
            spacing: home.between(13, 8)
            Image { source: "monitor-dot.svg"; width: home.between(30, stage.labelSize + 1); height: width; sourceSize: Qt.size(30, 30)
                    anchors.verticalCenter: parent.verticalCenter }
            Text { id: machine; text: desktop.name !== "" ? desktop.name : "—"; color: Theme.text
                   font.pixelSize: Math.round(home.between(big.font.pixelSize, stage.labelSize))
                   font.weight: home.t > .5 ? Font.DemiBold : Font.Bold
                   font.letterSpacing: home.between(-.6, 0); font.family: Theme.font }
            Text { text: desktop.serialTail; color: Theme.dim; anchors.baseline: machine.baseline
                   opacity: Math.max(0, 1 - home.t / .4)      // gone early on the way out, back late on the way home
                   font.pixelSize: 15; font.weight: Font.DemiBold; font.letterSpacing: .5; font.family: Theme.font }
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
                opacity: Math.max(0, 1 - home.t / .5)
            }
        }

        Preview {
            id: stage
            anchors { top: parent.top; topMargin: 8; horizontalCenter: parent.horizontalCenter }
            width: Math.min(860, win.width - 80)
            small: home.small
            // as large as the room above the grid allows
            screenHeight: home.small ? 108 : Math.max(150, Math.min(225, gridBox.y + grid.y - y - 20))
            app: home.last
            live: home.hovering
            t: home.t
            grow: home.grow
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
