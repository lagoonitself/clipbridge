#pragma once
#include <QObject>
#include <QProcess>

class Backend : public QObject {
    Q_OBJECT
    Q_PROPERTY(int status READ status NOTIFY statusChanged)
public:
    explicit Backend(QObject *parent = nullptr, const QString &script = {});
    int status() const { return m_status; }
    Q_INVOKABLE void primaryAction();
signals:
    void statusChanged();
private:
    QProcess check;
    QString path;
    int m_status = -1;
};
