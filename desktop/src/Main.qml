import QtQuick
import QtQuick.Controls
import QtQuick.Controls.Material
import QtQuick.Layouts

ApplicationWindow {
    id: win
    width: 490
    height: 410
    minimumWidth: 350
    minimumHeight: 400
    visible: true
    title: "Clipbridge"
    color: theme.background

    Material.theme: theme.light ? Material.Light : Material.Dark
    Material.accent: theme.accent
    Material.background: theme.background
    Material.foreground: theme.foreground

    readonly property bool rightToLeft: Qt.application.layoutDirection === Qt.RightToLeft

    Shortcut { sequence: "?"; onActivated: help.opened ? help.close() : help.open() }
    Shortcut { sequence: "Q"; onActivated: Qt.quit() }
    Shortcut { sequence: "Space"; onActivated: backend.primaryAction() }

    onActiveChanged: if (active) backend.primaryAction()
    Component.onCompleted: backend.primaryAction()

    // Right-to-left languages mirror the window; the Translator sets the
    // application's layout direction.
    Item {
        anchors.fill: parent
        LayoutMirroring.enabled: win.rightToLeft
        LayoutMirroring.childrenInherit: true

        ColumnLayout {
            anchors.centerIn: parent
            width: Math.min(parent.width - 48, 420)
            spacing: 16
            Image {
                source: "qrc:/clipbridge.svg"
                Layout.alignment: Qt.AlignHCenter
                sourceSize: Qt.size(60,60)
            }
            Label {
                objectName: "status"
                Layout.fillWidth: true
                horizontalAlignment: Text.AlignHCenter
                wrapMode: Text.Wrap
                text: [qsTr("Checking connection…"), qsTr("Ready to sync"), qsTr("Listener unavailable"),
                       qsTr("Connect Tailscale"), qsTr("iPhone offline")][backend.status+1] || qsTr("Check failed")
                font.pixelSize: 26
                font.bold: true
            }
            Label {
                Layout.fillWidth: true
                horizontalAlignment: Text.AlignHCenter
                wrapMode: Text.Wrap
                text: backend.status === 0 ? qsTr("Copy text or an image on either device, hold the iPhone Action Button, then paste on the other device.")
                      : backend.status === 3 ? qsTr("Open Tailscale on your iPhone and connect.")
                      : backend.status === 2 ? qsTr("Check Tailscale on this computer.")
                      : backend.status === -1 ? qsTr("Checking Tailscale and the clipboard listener.")
                      : qsTr("Check the Clipbridge socket and your desktop session.")
                font.pixelSize: 16
            }
            Label {
                Layout.fillWidth: true
                horizontalAlignment: Text.AlignHCenter
                wrapMode: Text.Wrap
                visible: backend.status === 0 || backend.status === 3
                color: theme.accent
                text: qsTr("Starts at login · Safe to close this window")
            }
            Button {
                id: refreshButton
                objectName: "refreshButton"
                Layout.alignment: Qt.AlignHCenter
                text: qsTr("Check again")
                highlighted: true
                // Material.roundedScale isn't inherited, and takes a binding,
                // not a literal number.
                Material.roundedScale: theme.radius
                focusPolicy: Qt.NoFocus
                onClicked: backend.primaryAction()
                // A highlighted button colors its caption by Material's own
                // rule, not Material.foreground, so it can't read on every accent.
                contentItem: Label {
                    text: refreshButton.text
                    font: refreshButton.font
                    color: theme.accentForeground
                    horizontalAlignment: Text.AlignHCenter
                    verticalAlignment: Text.AlignVCenter
                }
            }
        }
    }

    Popup {
        id: help
        objectName: "help"
        anchors.centerIn: Overlay.overlay
        modal: true
        focus: true
        padding: 24
        background: Rectangle {
            color: theme.background
            border.color: theme.colors.selection
            radius: theme.radius
        }

        ColumnLayout {
            spacing: 8
            // A popup is not an Item and doesn't inherit the window's
            // mirroring, so its content opts in.
            LayoutMirroring.enabled: win.rightToLeft
            LayoutMirroring.childrenInherit: true

            Repeater {
                model: [
                    { keys: "Space", action: qsTr("Check again") },
                    { keys: "?", action: qsTr("Show or hide the shortcuts") },
                    { keys: "Q", action: qsTr("Quit") }
                ]
                delegate: RowLayout {
                    required property var modelData
                    spacing: 24

                    Label {
                        Layout.preferredWidth: 64
                        text: modelData.keys
                        color: theme.accent
                        font.bold: true
                    }
                    Label { text: modelData.action }
                }
            }
        }
    }
}
