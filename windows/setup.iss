[Setup]
AppId=dev.ludwici.streamhelper
AppName=StreamHelper
AppVersion=0.5.2
DefaultDirName={autopf}\StreamHelper
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0.22000
OutputBaseFilename=StreamHelper-Setup
SetupIconFile=icons\icon.ico
Compression=lzma2
UninstallDisplayIcon={app}\streamhelper.exe

[Files]
Source: "target\release\streamhelper.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "vcam-output\VCamSampleSource.dll"; DestDir: "{app}"; DestName: "StreamHelperCamera.dll"; Flags: regserver ignoreversion
Source: "..\vcam-sample\LICENSE*"; DestDir: "{app}\licenses\vcam-sample"
Source: "licenses\*"; DestDir: "{app}\licenses"; Flags: recursesubdirs

[Icons]
Name: "{autoprograms}\StreamHelper"; Filename: "{app}\streamhelper.exe"

[Run]
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""StreamHelper discovery"" program=""{app}\streamhelper.exe"""; Flags: runhidden
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""StreamHelper discovery"" dir=in action=allow program=""{app}\streamhelper.exe"" protocol=UDP localport=48722 remoteip=LocalSubnet profile=private"; Flags: runhidden
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""StreamHelper LAN"" program=""{app}\streamhelper.exe"""; Flags: runhidden
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""StreamHelper LAN"" dir=in action=allow program=""{app}\streamhelper.exe"" protocol=TCP localport=48721 remoteip=LocalSubnet profile=private"; Flags: runhidden
Filename: "{app}\streamhelper.exe"; Description: "StreamHelper"; Flags: postinstall nowait skipifsilent runasoriginaluser

[UninstallRun]
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""StreamHelper discovery"" program=""{app}\streamhelper.exe"""; Flags: runhidden
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""StreamHelper LAN"" program=""{app}\streamhelper.exe"""; Flags: runhidden

[Code]
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  ResultCode: Integer;
  Legacy: String;
begin
  Result := '';
  Legacy := ExpandConstant('{app}\softcam.dll');
  if FileExists(Legacy) then
  begin
    if not Exec(ExpandConstant('{sys}\regsvr32.exe'), '/u /s "' + Legacy + '"', '', SW_HIDE, ewWaitUntilTerminated, ResultCode) then
      Result := 'Unable to unregister the old StreamHelper camera.'
    else if ResultCode <> 0 then
      Result := 'Close OBS and other camera applications before updating StreamHelper.';
  end;
end;
