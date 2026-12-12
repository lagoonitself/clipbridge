#include "backend.h"
#include <QDir>

Backend::Backend(QObject *parent, const QString &script) : QObject(parent),
    path(script.isEmpty() ? QDir::homePath()+"/.local/share/clipbridge/status.py" : script) {
    connect(&check, &QProcess::finished, this, [this](int code, QProcess::ExitStatus result) {
        m_status = result == QProcess::NormalExit ? code : 4;
        emit statusChanged();
    });
    connect(&check, &QProcess::errorOccurred, this, [this](QProcess::ProcessError){
        m_status = 4;
        emit statusChanged();
    });
}
void Backend::primaryAction() {
    if (check.state() != QProcess::NotRunning) return;
    m_status = -1;
    emit statusChanged();
    check.start("/usr/bin/python3", {path});
}
