/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import { FC } from "react";
import { Trash2 } from "@camunda/design-system/icons";
import { useQuery } from "@tanstack/react-query";
import useTranslate from "src/utility/localization";
import { useClampPageNumber, usePagination } from "src/utility/api";
import { groupQueries } from "src/utility/api/groups/queries";
import EntityList from "src/components/entityListV2";
import { useEntityModal } from "src/components/modalV2";
import { ErrorInlineNotification } from "src/components/notificationsV2/InlineNotification";
import DeleteModal from "src/pages/groups/detailV2/roles/DeleteModal";
import AssignRolesModal from "src/pages/groups/detailV2/roles/AssignRolesModal";
import TabEmptyState from "src/components/layoutV2/TabEmptyState";
import { useListPollingReload } from "src/utility/hooks/useListPollingReload";

type RolesProps = {
  groupId: string;
};

const Roles: FC<RolesProps> = ({ groupId }) => {
  const { t } = useTranslate("groups");
  const noop = () => {};

  const { pageParams, page, ...paginationCallbacks } = usePagination();
  const {
    data: roles,
    isLoading: loading,
    isSuccess: success,
    isPlaceholderData,
    refetch: reload,
    isFetching,
  } = useQuery({
    ...groupQueries.roles(groupId, pageParams),
    select: (data) => ({
      ...data,
      items: data.items.map((role) => ({ ...role, id: role.roleId })),
    }),
  });

  useClampPageNumber(
    page,
    paginationCallbacks.setPageNumber,
    roles?.page?.totalItems,
    isFetching,
  );

  const isRolesListEmpty = !roles || roles.page.totalItems === 0;
  const { startPolling } = useListPollingReload(
    reload,
    roles?.items ?? [],
    "roleId",
    roles?.page?.totalItems,
  );

  const [assignRoles, assignRolesModal] = useEntityModal(
    AssignRolesModal,
    noop,
    {
      assignedRoles: roles?.items || [],
    },
  );
  const openAssignModal = () => assignRoles({ id: groupId });
  const [unassignRole, unassignRoleModal] = useEntityModal(
    DeleteModal,
    () => startPolling(-1),
    {
      groupId,
    },
  );

  if (!loading && !success)
    return (
      <ErrorInlineNotification
        title={t("somethingsWrong")}
        subtitle={t("unableToLoadResource", {
          resourceType: t("role").toLowerCase(),
        })}
        actionButton={{
          label: t("retry"),
          onClick: () => {
            void reload();
          },
        }}
      />
    );

  if (success && !isPlaceholderData && isRolesListEmpty)
    return (
      <>
        <TabEmptyState
          childResourceTypeTranslationKey={"role"}
          parentResourceTypeTranslationKey={"group"}
          handleClick={openAssignModal}
          docsLinkPath="/components/admin/role/"
        />
        {assignRolesModal}
      </>
    );

  return (
    <>
      <EntityList
        data={roles?.items}
        headers={[
          { header: t("roleId"), key: "roleId", isSortable: true },
          { header: t("roleName"), key: "name", isSortable: true },
        ]}
        loading={loading || (isPlaceholderData && isRolesListEmpty)}
        addEntityLabel={t("assignRole")}
        onAddEntity={openAssignModal}
        searchPlaceholder={t("searchByRoleId")}
        menuItems={[
          {
            label: t("remove"),
            icon: Trash2,
            isDangerous: true,
            onClick: unassignRole,
          },
        ]}
        page={{ ...page, ...roles?.page }}
        {...paginationCallbacks}
      />
      {assignRolesModal}
      {unassignRoleModal}
    </>
  );
};

export default Roles;
