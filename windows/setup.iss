[Setup]
AppId=dev.ludwici.streamhelper
AppName=StreamHelper
AppVersion=0.3.0
DefaultDirName={autopf}\StreamHelper
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputBaseFilename=StreamHelper-Setup
SetupIconFile=icons\icon.ico
Compression=lzma2
UninstallDisplayIcon={app}\streamhelper.exe

[Files]
Source: "target\release\streamhelper.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\softcam\dist\bin\x64\softcam.dll"; DestDir: "{app}"; Flags: regserver ignoreversion
Source: "..\softcam\LICENSE*"; DestDir: "{app}\licenses\softcam"
Source: "licenses\*"; DestDir: "{app}\licenses"; Flags: recursesubdirs

[Icons]
Name: "{autoprograms}\StreamHelper"; Filename: "{app}\streamhelper.exe"

[Run]
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""StreamHelper LAN"" program=""{app}\streamhelper.exe"""; Flags: runhidden
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""StreamHelper LAN"" dir=in action=allow program=""{app}\streamhelper.exe"" protocol=TCP localport=48721 remoteip=LocalSubnet profile=private"; Flags: runhidden
Filename: "{app}\streamhelper.exe"; Description: "StreamHelper"; Flags: postinstall nowait skipifsilent runasoriginaluser

[UninstallRun]
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""StreamHelper LAN"" program=""{app}\streamhelper.exe"""; Flags: runhidden
