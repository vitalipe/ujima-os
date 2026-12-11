pragma Singleton
import QtQuick

// The app under the pointer: a launcher tile sets it, the launcher's header shows it.
QtObject {
    property var app: null      // {id, label, category, description}
    function enter(a) { app = a }
    function leave(a) { if (app && a && app.id === a.id) app = null }
}
