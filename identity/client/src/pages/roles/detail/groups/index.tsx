/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import { FC } from "react";
import { TrashCan } from "@carbon/react/icons";
import { C3EmptyState } from "@camunda/camunda-composite-components";
import useTranslate from "src/utility/localization";
import { getGroupsByRoleId } from "src/utility/api/roles";
import EntityList from "src/components/entityList";
import { useEntityModal } from "src/components/modal";
import AssignGroupsModal from "src/pages/roles/detail/groups/AssignGroupsModal";
import AssignGroupModal from "src/pages/roles/detail/groups/AssignGroupModal";
import DeleteModal from "src/pages/roles/detail/groups/DeleteModal";
import { GroupKeys } from "src/utility/api/groups";
import { useEnrichedGroups } from "src/components/global/useEnrichGroups";
import TabEmptyState from "src/components/layout/TabEmptyState";
import { useListPollingReload } from "src/utility/hooks/useListPollingReload";

type GroupsProps = {
  roleId: string;
  isCamundaGroupsEnabled: boolean;
};

const Groups: FC<GroupsProps> = ({ roleId, isCamundaGroupsEnabled }) => {
  const { t } = useTranslate("roles");

  const {
    groups,
    loading,
    success,
    reload,
    paginationProps,
    isPlaceholderData,
  } = useEnrichedGroups(
    "roles",
    getGroupsByRoleId,
    {
      roleId,
    },
    isCamundaGroupsEnabled,
  );

  const isGroupsEmpty = !groups || groups.length === 0;
  const { startPolling } = useListPollingReload(
    reload,
    groups,
    "groupId",
    paginationProps.page.totalItems,
  );
  const [assignGroups, assignGroupsModal] = useEntityModal(
    isCamundaGroupsEnabled ? AssignGroupsModal : AssignGroupModal,
    () => {},
    {
      assignedGroups: groups,
      onItemsAssigned: startPolling,
    },
  );
  const openAssignModal = () => assignGroups({ roleId });
  const [unassignGroup, unassignGroupModal] = useEntityModal(
    DeleteModal,
    () => startPolling(-1),
    {
      role: roleId,
    },
  );

  if (!loading && !success)
    return (
      <C3EmptyState
        heading={t("somethingsWrong")}
        description={t("unableToLoadResource", {
          resourceType: t("group").toLowerCase(),
        })}
        button={{ label: t("retry"), onClick: reload }}
      />
    );

  if (success && !isPlaceholderData && isGroupsEmpty)
    return (
      <>
        <TabEmptyState
          childResourceTypeTranslationKey={"group"}
          parentResourceTypeTranslationKey={"role"}
          handleClick={openAssignModal}
          docsLinkPath="/components/admin/group/"
        />
        {assignGroupsModal}
      </>
    );

  type GroupsListHeaders = {
    header: string;
    key: GroupKeys;
    isSortable?: boolean;
  }[];

  const groupsListHeaders: GroupsListHeaders = isCamundaGroupsEnabled
    ? [
        { header: t("groupId"), key: "groupId", isSortable: true },
        { header: t("groupName"), key: "name" },
      ]
    : [{ header: t("groupId"), key: "groupId", isSortable: true }];

  return (
    <>
      <EntityList
        data={groups}
        headers={groupsListHeaders}
        loading={loading || (isPlaceholderData && isGroupsEmpty)}
        addEntityLabel={t("assignGroup")}
        onAddEntity={openAssignModal}
        searchPlaceholder={t("searchByGroupId")}
        menuItems={[
          {
            label: t("remove"),
            icon: TrashCan,
            isDangerous: true,
            onClick: unassignGroup,
          },
        ]}
        {...paginationProps}
      />
      {assignGroupsModal}
      {unassignGroupModal}
    </>
  );
};

export default Groups;
