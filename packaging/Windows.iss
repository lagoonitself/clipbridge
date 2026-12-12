[Setup]
AppId=io.clipbridge.desktop
AppName=Clipbridge
AppVersion=0.1
AppPublisher=Clipbridge
AppPublisherURL=https://github.com/lagoonitself/clipbridge
PrivilegesRequired=lowest
DefaultDirName={localappdata}\Programs\Clipbridge
ArchitecturesAllowed=x64compatible
UninstallDisplayIcon={app}\Clipbridge.exe
SetupIconFile=..\build\Clipbridge.ico
OutputDir=..\dist
OutputBaseFilename=Clipbridge-Windows-x64-Setup
Compression=lzma2/fast
SolidCompression=yes
WizardStyle=modern

[Files]
Source: "..\dist\Clipbridge\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{userprograms}\Clipbridge"; Filename: "{app}\Clipbridge.exe"

[Run]
Filename: "{app}\Clipbridge.exe"; Description: "Open Clipbridge"; Flags: nowait postinstall skipifsilent
